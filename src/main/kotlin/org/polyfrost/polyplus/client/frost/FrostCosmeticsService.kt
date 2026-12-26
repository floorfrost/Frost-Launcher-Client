package org.polyfrost.polyplus.client.frost

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import com.google.common.hash.Hashing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import net.minecraft.resources.Identifier
import org.apache.logging.log4j.LogManager
import org.polyfrost.compose.backend.asComposeImageBitmap
import org.polyfrost.compose.render.PolyBitmap
import org.polyfrost.polyplus.PolyPlusConstants
import org.polyfrost.polyplus.client.PolyPlusClient
import org.polyfrost.polyplus.client.cosmetics.CapeResolver
import org.polyfrost.polyplus.client.cosmetics.MojangSkinService
import org.polyfrost.polyplus.client.cosmetics.assets.RemoteTextures
import org.polyfrost.polyplus.client.cosmetics.colors.writeAtomically
import org.polyfrost.polyplus.client.cosmetics.outfits.SkinModel
import org.polyfrost.polyplus.client.gui.preview.PreviewSkin
import org.polyfrost.polyplus.client.utils.ClientPlatform
import org.polyfrost.polyplus.client.utils.runSuspendCatching
import org.polyfrost.polyplus.libs.ktor.client.request.delete
import org.polyfrost.polyplus.libs.ktor.client.request.get
import org.polyfrost.polyplus.libs.ktor.client.request.header
import org.polyfrost.polyplus.libs.ktor.client.request.parameter
import org.polyfrost.polyplus.libs.ktor.client.request.request
import org.polyfrost.polyplus.libs.ktor.client.request.setBody
import org.polyfrost.polyplus.libs.ktor.client.statement.bodyAsBytes
import org.polyfrost.polyplus.libs.ktor.client.statement.bodyAsText
import org.polyfrost.polyplus.libs.ktor.http.ContentType
import org.polyfrost.polyplus.libs.ktor.http.HttpHeaders
import org.polyfrost.polyplus.libs.ktor.http.HttpMethod
import org.polyfrost.polyplus.libs.ktor.http.contentType
import org.polyfrost.polyplus.libs.ktor.http.isSuccess
import org.w3c.dom.Node
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO
import javax.imageio.metadata.IIOMetadata
import kotlin.math.max
import kotlin.math.roundToInt

@Serializable
data class FrostCustomCape(
    val id: String,
    val name: String,
    val url: String,
    val animated: Boolean = false,
    val builtIn: Boolean = false,
    val createdAt: Long = 0L,
)

@Serializable
data class FrostCommunitySkin(
    val id: String,
    val name: String,
    val url: String,
    val slim: Boolean = false,
    val uploadedBy: String = "",
    val createdAt: Long = 0L,
    val localOnly: Boolean = false,
)

@Serializable
private data class FrostWardrobeSave(
    val equippedCapeId: String? = null,
    val activeSkinUrl: String? = null,
    val activeSkinSlim: Boolean = false,
    val activeSkinName: String? = null,
)

internal class FrostPlayerCosmeticEntry(
    val usernameLower: String,
    val skinUrl: String?,
    val slim: Boolean,
    val capeUrl: String?,
    val fetchedAtMs: Long,
)

internal class DecodedCapeAnimation(
    val frames: List<Identifier>,
    val delaysMs: LongArray,
) {
    val totalDurationMs: Long = delaysMs.sum().coerceAtLeast(100L)

    fun currentTexture(nowMs: Long = System.currentTimeMillis()): Identifier {
        if (frames.size <= 1) return frames.first()
        var elapsed = nowMs % totalDurationMs
        for (i in delaysMs.indices) {
            val d = delaysMs[i]
            if (elapsed < d) return frames[i]
            elapsed -= d
        }
        return frames.first()
    }
}

object FrostCosmeticsService {
    private val LOGGER = LogManager.getLogger("Frost/Cosmetics")
    private const val PLAYER_REFRESH_TTL_MS = 20_000L
    private const val MAX_GIF_FRAMES = 32
    private const val MAX_CAPE_BYTES = 4 * 1024 * 1024
    private const val MAX_FIRESTORE_DATA_URI_BYTES = 700_000
    private val LEGACY_LIMB_COPIES = listOf(
        intArrayOf(24, 48, 20, 52, 4, 16, 8, 20),
        intArrayOf(28, 48, 24, 52, 8, 16, 12, 20),
        intArrayOf(20, 52, 16, 64, 8, 20, 12, 32),
        intArrayOf(24, 52, 20, 64, 4, 20, 8, 32),
        intArrayOf(28, 52, 24, 64, 0, 20, 4, 32),
        intArrayOf(32, 52, 28, 64, 12, 20, 16, 32),
        intArrayOf(40, 48, 36, 52, 44, 16, 48, 20),
        intArrayOf(44, 48, 40, 52, 48, 16, 52, 20),
        intArrayOf(36, 52, 32, 64, 48, 20, 52, 32),
        intArrayOf(40, 52, 36, 64, 44, 20, 48, 32),
        intArrayOf(44, 52, 40, 64, 40, 20, 44, 32),
        intArrayOf(48, 52, 44, 64, 52, 20, 56, 32),
    )

    private val initialized = AtomicBoolean(false)
    private val writeMutex = Mutex()
    private val wardrobeFile: File get() = File(FrostFirebaseConfig.dataDir(), "frost_wardrobe.json")
    private val customCapesFile: File get() = File(FrostFirebaseConfig.dataDir(), "frost_capes.json")
    private val savedSkinsFile: File get() = File(FrostFirebaseConfig.dataDir(), "frost_skins.json")

    var capes by mutableStateOf<List<FrostCustomCape>>(emptyList())
        private set

    var equippedCapeId by mutableStateOf<String?>(null)
        private set

    var communitySkins by mutableStateOf<List<FrostCommunitySkin>>(emptyList())
        private set

    var savedSkins by mutableStateOf<List<FrostCommunitySkin>>(emptyList())
        private set

    var activeSkinUrl by mutableStateOf<String?>(null)
        private set

    var activeSkinSlim by mutableStateOf(false)
        private set

    var loading by mutableStateOf(false)
        private set

    var busy by mutableStateOf(false)
        private set

    var capeVersion by mutableIntStateOf(0)
        private set

    var skinVersion by mutableIntStateOf(0)
        private set

    private val decodedCapes = ConcurrentHashMap<String, DecodedCapeAnimation>()
    private val pendingCapes = ConcurrentHashMap.newKeySet<String>()
    private val failedCapes = ConcurrentHashMap<String, Long>()

    private val decodedSkins = ConcurrentHashMap<String, PreviewSkin>()
    private val skinBitmaps = ConcurrentHashMap<String, ImageBitmap>()
    private val pendingSkins = ConcurrentHashMap.newKeySet<String>()
    private val failedSkins = ConcurrentHashMap<String, Long>()

    private val playerCosmetics = ConcurrentHashMap<String, FrostPlayerCosmeticEntry>()
    private val pendingPlayers = ConcurrentHashMap.newKeySet<String>()

    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        loadLocalState()
        PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            refreshAll()
        }
    }

    fun onSignedIn() {
        PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            refreshAll()
        }
    }

    fun onSignedOut() {
        PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            refreshCommunitySkins()
        }
    }

    internal fun onTexturesReleased() {
        val skinsRemoved = pruneStaleCacheEntries(decodedSkins) { hash, _ ->
            RemoteTextures.isRegistered(skinTexturePath(hash))
        }
        val capesRemoved = pruneStaleCacheEntries(decodedCapes) { _, cape ->
            isCapeRegistered(cape, RemoteTextures::isRegistered)
        }
        if (skinsRemoved) skinVersion++
        if (capesRemoved) capeVersion++
        if (skinsRemoved || capesRemoved) CapeResolver.invalidate()
    }

    fun hasActiveAnimatedCape(): Boolean {
        val equipped = equippedCapeId?.let { id -> capes.firstOrNull { it.id == id } }
        if (equipped != null) {
            val anim = decodedCapes[urlHash(equipped.url)]
            if (anim != null && anim.frames.size > 1) return true
        }
        return playerCosmetics.values.any { entry ->
            val url = entry.capeUrl ?: return@any false
            val anim = decodedCapes[urlHash(url)]
            anim != null && anim.frames.size > 1
        }
    }

    fun capeTextureFor(playerName: String?): Identifier? {
        val localName = runCatching { ClientPlatform.localPlayerName() }.getOrNull()
        if (playerName == null || playerName.equals(localName, ignoreCase = true)) {
            val localCapeUrl = equippedCapeId?.let { id -> capes.firstOrNull { it.id == id }?.url }
            if (!localCapeUrl.isNullOrBlank()) {
                return resolveCapeTexture(localCapeUrl)
            }
        }
        val key = playerName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val cached = playerCosmetics[key]
        val now = System.currentTimeMillis()
        if (cached == null || now - cached.fetchedAtMs > PLAYER_REFRESH_TTL_MS) {
            triggerPlayerFetch(key)
        }
        val capeUrl = cached?.capeUrl?.takeIf { it.isNotBlank() } ?: return null
        return resolveCapeTexture(capeUrl)
    }

    fun capePreviewTexture(url: String): Identifier? = resolveCapeTexture(url)

    fun skinForPlayer(playerId: UUID, playerName: String?): PreviewSkin? {
        val localUuid = runCatching { ClientPlatform.localPlayerUuid() }.getOrNull()
        val localName = runCatching { ClientPlatform.localPlayerName() }.getOrNull()
        val isLocal = playerId == localUuid || (playerName != null && playerName.equals(localName, ignoreCase = true))
        if (isLocal) {
            val localUrl = activeSkinUrl?.takeIf { it.isNotBlank() }
            if (localUrl != null) {
                return resolveSkin(localUrl, activeSkinSlim)
            }
        }
        val key = playerName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val cached = playerCosmetics[key]
        val now = System.currentTimeMillis()
        if (cached == null || now - cached.fetchedAtMs > PLAYER_REFRESH_TTL_MS) {
            triggerPlayerFetch(key)
        }
        val skinUrl = cached?.skinUrl?.takeIf { it.isNotBlank() } ?: return null
        return resolveSkin(skinUrl, cached.slim)
    }

    fun skinBitmap(url: String, slim: Boolean): ImageBitmap? {
        val hash = urlHash(url)
        skinBitmaps[hash]?.let { return it }
        resolveSkin(url, slim)
        return null
    }

    suspend fun refreshAll() = withContext(Dispatchers.IO) {
        loading = true
        try {
            refreshCommunitySkins()
            val uid = FrostAuthService.uid
            val token = FrostAuthService.validToken()
            if (uid != null && token != null) {
                fetchUserCapes(uid, token)
                fetchUserWardrobeState(uid, token)
            }
            val mcName = runCatching { ClientPlatform.localPlayerName() }.getOrNull()
            if (!mcName.isNullOrBlank()) {
                fetchPlayerCosmetics(mcName.lowercase())
            }
        } finally {
            loading = false
            ClientPlatform.runOnMain {
                capeVersion++
                skinVersion++
                CapeResolver.invalidate()
            }
        }
    }

    suspend fun equipCape(cape: FrostCustomCape?): Result<Unit> = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            busy = true
            try {
                val nextId = cape?.id
                equippedCapeId = nextId
                if (cape != null) resolveCapeTexture(cape.url)
                saveLocalWardrobeState()
                ClientPlatform.runOnMain {
                    capeVersion++
                    CapeResolver.invalidate()
                }
                val uid = FrostAuthService.uid
                val token = FrostAuthService.validToken()
                if (uid != null && token != null) {
                    patchFirestoreDoc(
                        "users/$uid/wardrobe/data",
                        buildJsonObject {
                            put("equippedCapeId", nextId?.let { fsString(it) } ?: fsNull())
                            put("updatedAt", fsInt(System.currentTimeMillis()))
                        },
                        listOf("equippedCapeId", "updatedAt"),
                        token,
                    )
                    val mcName = runCatching { ClientPlatform.localPlayerName() }.getOrNull()?.takeIf { it.isNotBlank() }
                    if (mcName != null) {
                        val lower = mcName.lowercase()
                        patchFirestoreDoc(
                            "playerCosmetics/$lower",
                            buildJsonObject {
                                put("username", fsString(mcName))
                                put("capeUrl", cape?.url?.let { fsString(it) } ?: fsNull())
                                put("updatedAt", fsInt(System.currentTimeMillis()))
                            },
                            listOf("username", "capeUrl", "updatedAt"),
                            token,
                        )
                        playerCosmetics.remove(lower)
                    }
                }
                Result.success(Unit)
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                busy = false
            }
        }
    }

    suspend fun addCapeFromBytes(name: String, rawBytes: ByteArray): Result<FrostCustomCape> = withContext(Dispatchers.IO) {
        if (rawBytes.size > MAX_CAPE_BYTES) {
            return@withContext Result.failure(IllegalArgumentException("Cape file is too large (max 4 MB)."))
        }
        val gif = isGif(rawBytes)
        val mime = if (gif) "image/gif" else "image/png"
        val cleanName = name.trim().ifEmpty { "Custom Cape" }.take(40)
        val id = "cape_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val dataUri = "data:$mime;base64,${Base64.getEncoder().encodeToString(rawBytes)}"
        val hash = urlHash(dataUri)
        val decoded = decodeCapeBytes(hash, rawBytes, dataUri)
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid PNG or GIF cape image."))
        decodedCapes[hash] = decoded
        val cape = FrostCustomCape(
            id = id,
            name = cleanName,
            url = dataUri,
            animated = gif || decoded.frames.size > 1,
            createdAt = System.currentTimeMillis(),
        )
        writeMutex.withLock {
            capes = listOf(cape) + capes.filterNot { it.id == id }
            saveLocalCapes()
        }
        val uid = FrostAuthService.uid
        val token = FrostAuthService.validToken()
        if (uid != null && token != null && rawBytes.size <= MAX_FIRESTORE_DATA_URI_BYTES) {
            val session = FrostAuthService.session
            patchFirestoreDoc(
                "users/$uid/customCapes/$id",
                buildJsonObject {
                    put("id", fsString(id))
                    put("name", fsString(cleanName))
                    put("url", fsString(dataUri))
                    put("animated", fsBool(cape.animated))
                    put("builtIn", fsBool(false))
                    put("uploadedBy", fsString(session?.displayName ?: ClientPlatform.localPlayerName()))
                    put("uploadedByUid", fsString(uid))
                    put("createdAt", fsInt(cape.createdAt))
                },
                null,
                token,
            )
        }
        equipCape(cape)
        Result.success(cape)
    }

    suspend fun addCapeFromUrl(name: String, url: String): Result<FrostCustomCape> = withContext(Dispatchers.IO) {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("https://", true) && !cleanUrl.startsWith("http://", true)) {
            return@withContext Result.failure(IllegalArgumentException("Enter a valid https:// cape image URL."))
        }
        val bytes = runSuspendCatching { PolyPlusClient.HTTP.get(cleanUrl).let { check(it.status.isSuccess()); it.bodyAsBytes() } }
            .getOrElse { return@withContext Result.failure(IllegalArgumentException("Could not download cape image.")) }
        val hash = urlHash(cleanUrl)
        val decoded = decodeCapeBytes(hash, bytes, cleanUrl)
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid PNG or GIF cape image."))
        decodedCapes[hash] = decoded
        val cleanName = name.trim().ifEmpty { "Custom Cape" }.take(40)
        val id = "cape_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val cape = FrostCustomCape(
            id = id,
            name = cleanName,
            url = cleanUrl,
            animated = isGif(bytes) || decoded.frames.size > 1,
            createdAt = System.currentTimeMillis(),
        )
        writeMutex.withLock {
            capes = listOf(cape) + capes.filterNot { it.id == id }
            saveLocalCapes()
        }
        val uid = FrostAuthService.uid
        val token = FrostAuthService.validToken()
        if (uid != null && token != null) {
            val session = FrostAuthService.session
            patchFirestoreDoc(
                "users/$uid/customCapes/$id",
                buildJsonObject {
                    put("id", fsString(id))
                    put("name", fsString(cleanName))
                    put("url", fsString(cleanUrl))
                    put("animated", fsBool(cape.animated))
                    put("builtIn", fsBool(false))
                    put("uploadedBy", fsString(session?.displayName ?: ClientPlatform.localPlayerName()))
                    put("uploadedByUid", fsString(uid))
                    put("createdAt", fsInt(cape.createdAt))
                },
                null,
                token,
            )
        }
        equipCape(cape)
        Result.success(cape)
    }

    suspend fun deleteCape(cape: FrostCustomCape): Result<Unit> = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            capes = capes.filterNot { it.id == cape.id }
            saveLocalCapes()
        }
        if (equippedCapeId == cape.id) equipCape(null)
        val uid = FrostAuthService.uid
        val token = FrostAuthService.validToken()
        if (uid != null && token != null) {
            runSuspendCatching {
                PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.FIRESTORE_BASE}/users/$uid/customCapes/${cape.id}") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
            }
        }
        ClientPlatform.runOnMain { capeVersion++ }
        Result.success(Unit)
    }

    suspend fun wearSkin(name: String, url: String?, rawBytes: ByteArray?, slim: Boolean): Result<FrostCommunitySkin> = withContext(Dispatchers.IO) {
        busy = true
        try {
            val bytes = rawBytes ?: url?.let { downloadBytes(it).getOrNull() }
                ?: return@withContext Result.failure(IllegalArgumentException("Could not load skin image."))
            val img = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull()
                ?: return@withContext Result.failure(IllegalArgumentException("Invalid skin image."))
            if (img.width < 64 || (img.height != 64 && img.height != 32 && img.height != 128)) {
                return@withContext Result.failure(IllegalArgumentException("Skins must be 64x64 or 64x32 PNGs."))
            }
            val normalizedBytes = normalizeSkinToPng(img)
            val finalUrl = url?.takeIf { it.startsWith("http", true) }
                ?: "data:image/png;base64,${Base64.getEncoder().encodeToString(normalizedBytes)}"
            val hash = urlHash(finalUrl)
            val preview = decodeSkinImage(hash, normalizedBytes, slim)
                ?: return@withContext Result.failure(IllegalArgumentException("Could not register skin texture."))
            decodedSkins[hash] = preview
            val cleanName = name.trim().ifEmpty { "Custom Skin" }.take(40)
            val skin = FrostCommunitySkin(
                id = "skin_${hash.take(12)}",
                name = cleanName,
                url = finalUrl,
                slim = slim,
                uploadedBy = FrostAuthService.session?.displayName ?: ClientPlatform.localPlayerName(),
                createdAt = System.currentTimeMillis(),
                localOnly = true,
            )
            writeMutex.withLock {
                savedSkins = (listOf(skin) + savedSkins.filterNot { it.url == finalUrl }).take(40)
                activeSkinUrl = finalUrl
                activeSkinSlim = slim
                saveLocalSkins()
                saveLocalWardrobeState()
            }
            ClientPlatform.runOnMain {
                skinVersion++
                CapeResolver.invalidate()
            }
            // Also update Mojang profile when Microsoft account is available (best effort)
            PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
                runSuspendCatching {
                    val owner = ClientPlatform.localPlayerUuid()
                    val model = if (slim) SkinModel.Slim else SkinModel.Classic
                    MojangSkinService.uploadSkin(normalizedBytes, model, owner)
                }
            }
            val token = FrostAuthService.validToken()
            val mcName = runCatching { ClientPlatform.localPlayerName() }.getOrNull()?.takeIf { it.isNotBlank() }
            if (token != null && mcName != null && (finalUrl.startsWith("http", true) || normalizedBytes.size <= MAX_FIRESTORE_DATA_URI_BYTES)) {
                val lower = mcName.lowercase()
                patchFirestoreDoc(
                    "playerCosmetics/$lower",
                    buildJsonObject {
                        put("username", fsString(mcName))
                        put("skinUrl", fsString(finalUrl))
                        put("slim", fsBool(slim))
                        put("updatedAt", fsInt(System.currentTimeMillis()))
                    },
                    listOf("username", "skinUrl", "slim", "updatedAt"),
                    token,
                )
                playerCosmetics.remove(lower)
            }
            Result.success(skin)
        } finally {
            busy = false
        }
    }

    suspend fun clearSkinOverride(): Result<Unit> = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            activeSkinUrl = null
            saveLocalWardrobeState()
        }
        ClientPlatform.runOnMain {
            skinVersion++
            CapeResolver.invalidate()
        }
        Result.success(Unit)
    }

    private fun triggerPlayerFetch(usernameLower: String) {
        if (!pendingPlayers.add(usernameLower)) return
        PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            try {
                fetchPlayerCosmetics(usernameLower)
            } finally {
                pendingPlayers.remove(usernameLower)
            }
        }
    }

    private suspend fun fetchPlayerCosmetics(usernameLower: String) {
        val doc = runSuspendCatching {
            val resp = PolyPlusClient.HTTP.get("${FrostFirebaseConfig.FIRESTORE_BASE}/playerCosmetics/$usernameLower")
            if (!resp.status.isSuccess()) return@runSuspendCatching null
            FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText())
        }.getOrNull()
        val fields = doc?.get("fields")?.jsonObject
        val skinUrl = fields?.string("skinUrl")
        val slim = fields?.bool("slim") ?: false
        val capeUrl = fields?.string("capeUrl")
        playerCosmetics[usernameLower] = FrostPlayerCosmeticEntry(
            usernameLower = usernameLower,
            skinUrl = skinUrl,
            slim = slim,
            capeUrl = capeUrl,
            fetchedAtMs = System.currentTimeMillis(),
        )
        if (!capeUrl.isNullOrBlank()) resolveCapeTexture(capeUrl)
        if (!skinUrl.isNullOrBlank()) resolveSkin(skinUrl, slim)
        ClientPlatform.runOnMain { CapeResolver.invalidate() }
    }

    private suspend fun refreshCommunitySkins() {
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.FIRESTORE_BASE}/communitySkins") {
                parameter("pageSize", "50")
            }
        }.getOrNull() ?: return
        if (!resp.status.isSuccess()) return
        val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText()) }.getOrNull() ?: return
        val docs = obj["documents"]?.jsonArray ?: return
        val loaded = docs.mapNotNull { docEl ->
            val docObj = docEl.jsonObject
            val fields = docObj["fields"]?.jsonObject ?: return@mapNotNull null
            val url = fields.string("url") ?: return@mapNotNull null
            val docId = docObj["name"]?.jsonPrimitive?.content?.substringAfterLast('/') ?: fields.string("id") ?: urlHash(url).take(12)
            FrostCommunitySkin(
                id = docId,
                name = fields.string("name") ?: "Frost Skin",
                url = url,
                slim = fields.bool("slim") ?: false,
                uploadedBy = fields.string("uploadedBy").orEmpty(),
                createdAt = fields.long("createdAt") ?: 0L,
            )
        }.sortedByDescending { it.createdAt }
        communitySkins = loaded
        ClientPlatform.runOnMain { skinVersion++ }
    }

    private suspend fun fetchUserCapes(uid: String, token: String) {
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.FIRESTORE_BASE}/users/$uid/customCapes") {
                parameter("pageSize", "50")
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }.getOrNull() ?: return
        if (!resp.status.isSuccess()) return
        val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText()) }.getOrNull() ?: return
        val docs = obj["documents"]?.jsonArray ?: return
        val remote = docs.mapNotNull { docEl ->
            val docObj = docEl.jsonObject
            val fields = docObj["fields"]?.jsonObject ?: return@mapNotNull null
            val url = fields.string("url") ?: return@mapNotNull null
            val docId = docObj["name"]?.jsonPrimitive?.content?.substringAfterLast('/') ?: fields.string("id") ?: urlHash(url).take(12)
            FrostCustomCape(
                id = docId,
                name = fields.string("name") ?: "Custom Cape",
                url = url,
                animated = fields.bool("animated") ?: false,
                builtIn = fields.bool("builtIn") ?: false,
                createdAt = fields.long("createdAt") ?: 0L,
            )
        }
        val merged = (remote + capes.filter { r -> remote.none { it.id == r.id } })
            .sortedByDescending { it.createdAt }
        capes = merged
        saveLocalCapes()
    }

    private suspend fun fetchUserWardrobeState(uid: String, token: String) {
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.FIRESTORE_BASE}/users/$uid/wardrobe/data") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }.getOrNull() ?: return
        if (!resp.status.isSuccess()) return
        val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText()) }.getOrNull() ?: return
        val fields = obj["fields"]?.jsonObject ?: return
        val remoteCape = fields.string("equippedCapeId")
        equippedCapeId = remoteCape
        saveLocalWardrobeState()
        remoteCape?.let { cid -> capes.firstOrNull { it.id == cid }?.let { resolveCapeTexture(it.url) } }
    }

    private suspend fun patchFirestoreDoc(path: String, fields: JsonObject, mask: List<String>?, token: String) {
        runSuspendCatching {
            val body = buildJsonObject { put("fields", fields) }.toString()
            PolyPlusClient.HTTP.request("${FrostFirebaseConfig.FIRESTORE_BASE}/$path") {
                method = HttpMethod.Patch
                header(HttpHeaders.Authorization, "Bearer $token")
                mask?.forEach { parameter("updateMask.fieldPaths", it) }
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }
    }

    private fun resolveCapeTexture(url: String): Identifier? {
        val hash = urlHash(url)
        cachedCapeIfRegistered(decodedCapes, hash, RemoteTextures::isRegistered)?.let { return it }
        if (System.currentTimeMillis() < (failedCapes[hash] ?: 0L)) return null
        if (!pendingCapes.add(hash)) return null
        PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            try {
                val bytes = downloadBytes(url).getOrThrow()
                val decoded = decodeCapeBytes(hash, bytes, url) ?: error("Invalid cape image")
                decodedCapes[hash] = decoded
                failedCapes.remove(hash)
                ClientPlatform.runOnMain {
                    capeVersion++
                    CapeResolver.invalidate()
                }
            } catch (t: Throwable) {
                failedCapes[hash] = System.currentTimeMillis() + 30_000L
                LOGGER.debug("Failed loading Frost cape {}: {}", hash, t.message)
            } finally {
                pendingCapes.remove(hash)
            }
        }
        return null
    }

    private fun resolveSkin(url: String, slim: Boolean): PreviewSkin? {
        val hash = urlHash(url)
        cachedSkinIfRegistered(decodedSkins, hash, slim, RemoteTextures::isRegistered)?.let { return it }
        if (System.currentTimeMillis() < (failedSkins[hash] ?: 0L)) return null
        if (!pendingSkins.add(hash)) return null
        PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            try {
                val bytes = downloadBytes(url).getOrThrow()
                val skin = decodeSkinImage(hash, bytes, slim) ?: error("Invalid skin image")
                decodedSkins[hash] = skin
                failedSkins.remove(hash)
                ClientPlatform.runOnMain {
                    skinVersion++
                    CapeResolver.invalidate()
                }
            } catch (t: Throwable) {
                failedSkins[hash] = System.currentTimeMillis() + 30_000L
                LOGGER.debug("Failed loading Frost skin {}: {}", hash, t.message)
            } finally {
                pendingSkins.remove(hash)
            }
        }
        return null
    }

    private suspend fun downloadBytes(url: String): Result<ByteArray> = runSuspendCatching {
        if (url.startsWith("data:", ignoreCase = true)) {
            val comma = url.indexOf(',')
            check(comma > 0) { "Malformed data URI" }
            val b64 = url.substring(comma + 1).replace("\\s+".toRegex(), "")
            Base64.getDecoder().decode(b64)
        } else {
            val resp = PolyPlusClient.HTTP.get(url)
            check(resp.status.isSuccess()) { "HTTP ${resp.status}" }
            resp.bodyAsBytes()
        }
    }

    private fun decodeSkinImage(hash: String, bytes: ByteArray, slim: Boolean): PreviewSkin? {
        val raw = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull() ?: return null
        val modern = if (raw.height == 32) modernSkinLayout(raw) else raw
        val rgba = argbToRgba(modern)
        val pathId = skinTexturePath(hash)
        RemoteTextures.registerPixels(pathId, modern.width, modern.height, rgba, keepOnReset = true)
        skinBitmaps[hash] = PolyBitmap.fromAwt(modern).asComposeImageBitmap()
        return PreviewSkin(skinTextureLocation(hash), slim)
    }

    private fun decodeCapeBytes(hash: String, rawBytes: ByteArray, url: String): DecodedCapeAnimation? {
        val frames = mutableListOf<Pair<BufferedImage, Long>>()
        if (isGif(rawBytes) || url.startsWith("data:image/gif", true) || url.lowercase(Locale.ROOT).endsWith(".gif")) {
            decodeGifFrames(rawBytes).forEach { frames.add(it) }
        }
        if (frames.isEmpty()) {
            val img = runCatching { ImageIO.read(ByteArrayInputStream(rawBytes)) }.getOrNull() ?: return null
            frames.add(normalizeCapeLayout(img) to 100L)
        }
        val ids = mutableListOf<Identifier>()
        val delays = LongArray(frames.size)
        for (i in frames.indices) {
            val (img, delay) = frames[i]
            val id = capeTextureLocation(hash, i)
            val rgba = argbToRgba(img)
            RemoteTextures.registerPixels(id, img.width, img.height, rgba, keepOnReset = true)
            ids.add(id)
            delays[i] = delay
        }
        return DecodedCapeAnimation(ids, delays)
    }

    private fun decodeGifFrames(gifBytes: ByteArray): List<Pair<BufferedImage, Long>> {
        val result = mutableListOf<Pair<BufferedImage, Long>>()
        runCatching {
            ImageIO.createImageInputStream(ByteArrayInputStream(gifBytes)).use { stream ->
                val reader = ImageIO.getImageReadersByFormatName("gif").asSequence().firstOrNull() ?: return emptyList()
                try {
                    reader.setInput(stream, false)
                    val count = minOf(reader.getNumImages(true), MAX_GIF_FRAMES)
                    if (count <= 0) return emptyList()
                    var canvasW = 0
                    var canvasH = 0
                    val streamMeta = reader.streamMetadata
                    if (streamMeta != null) {
                        val root = streamMeta.getAsTree(streamMeta.nativeMetadataFormatName)
                        findChild(root, "LogicalScreenDescriptor")?.let { lsd ->
                            canvasW = readIntAttr(lsd, "logicalScreenWidth", 0)
                            canvasH = readIntAttr(lsd, "logicalScreenHeight", 0)
                        }
                    }
                    val first = reader.read(0)
                    if (canvasW <= 0) canvasW = first.width
                    if (canvasH <= 0) canvasH = first.height
                    var master = BufferedImage(canvasW, canvasH, BufferedImage.TYPE_INT_ARGB)
                    var prevSnapshot: BufferedImage? = null
                    for (i in 0 until count) {
                        val rawFrame = if (i == 0) first else reader.read(i)
                        val meta: IIOMetadata? = reader.getImageMetadata(i)
                        var left = 0
                        var top = 0
                        var delayMs = 100L
                        var disposal = "none"
                        if (meta != null) {
                            val root = meta.getAsTree(meta.nativeMetadataFormatName)
                            findChild(root, "ImageDescriptor")?.let { desc ->
                                left = readIntAttr(desc, "imageLeftPosition", 0)
                                top = readIntAttr(desc, "imageTopPosition", 0)
                            }
                            findChild(root, "GraphicControlExtension")?.let { gce ->
                                val delayCs = readIntAttr(gce, "delayTime", 10)
                                delayMs = if (delayCs <= 1) 100L else maxOf(20L, delayCs * 10L)
                                disposal = readStrAttr(gce, "disposalMethod", "none")
                            }
                        }
                        if (disposal == "restoreToPrevious") prevSnapshot = copyImage(master)
                        master.createGraphics().apply {
                            composite = AlphaComposite.SrcOver
                            drawImage(rawFrame, left, top, null)
                            dispose()
                        }
                        result.add(normalizeCapeLayout(copyImage(master)) to delayMs)
                        if (disposal == "restoreToBackgroundColor") {
                            master.createGraphics().apply {
                                composite = AlphaComposite.Clear
                                fillRect(left, top, rawFrame.width, rawFrame.height)
                                dispose()
                            }
                        } else if (disposal == "restoreToPrevious" && prevSnapshot != null) {
                            master = prevSnapshot
                        }
                    }
                } finally {
                    reader.dispose()
                }
            }
        }
        return result
    }

    private fun normalizeCapeLayout(src: BufferedImage): BufferedImage {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        if (w == 2 * h) return ensureElytraArtwork(src)
        if (w * 17 == h * 22) {
            val outW = max(64, ((w * 64.0) / 22.0).roundToInt())
            val outH = max(32, ((h * 32.0) / 17.0).roundToInt())
            val canvas = BufferedImage(outW, outH, BufferedImage.TYPE_INT_ARGB)
            canvas.createGraphics().apply {
                setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
                drawImage(src, 0, 0, w, h, null)
                dispose()
            }
            return ensureElytraArtwork(canvas)
        }
        val canvas = BufferedImage(128, 64, BufferedImage.TYPE_INT_ARGB)
        canvas.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
            color = Color(15, 23, 42, 255)
            fillRect(0, 0, 46, 36)
            drawImage(src, 2, 2, 20, 32, null)
            drawImage(src, 24, 2, 20, 32, null)
            dispose()
        }
        return ensureElytraArtwork(canvas)
    }

    private fun ensureElytraArtwork(sheet: BufferedImage): BufferedImage {
        val w = sheet.width
        val h = sheet.height
        if (w <= 0 || w != 2 * h) return sheet
        val s = w / 64.0
        val ex = (22 * s).roundToInt()
        val ew = (24 * s).roundToInt()
        val eh = (22 * s).roundToInt()
        if (ex + ew > w || eh > h) return sheet
        val cx0 = (24 * s).roundToInt()
        val cy0 = (2 * s).roundToInt()
        val cx1 = minOf(w, (44 * s).roundToInt())
        val cy1 = minOf(h, (20 * s).roundToInt())
        for (y in cy0 until cy1) {
            for (x in cx0 until cx1) {
                if (((sheet.getRGB(x, y) ushr 24) and 0xFF) > 0) return sheet
            }
        }
        val copy = copyImage(sheet)
        val g: Graphics2D = copy.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
        val borderW = max(1, (12 * s).roundToInt())
        val borderH = max(1, (17 * s).roundToInt())
        val fx = (1 * s).roundToInt()
        val fy = (1 * s).roundToInt()
        val fw = max(1, (10 * s).roundToInt())
        val fh = max(1, (16 * s).roundToInt())
        val ix = (12 * s).roundToInt()
        val edgeY = (2 * s).roundToInt()
        val wingW = max(1, (10 * s).roundToInt())
        val wingH = max(1, (20 * s).roundToInt())
        g.drawImage(copy, ex, 0, ex + ew, eh, 0, 0, borderW, borderH, null)
        g.drawImage(copy, (24 * s).roundToInt(), edgeY, (24 * s).roundToInt() + wingW, edgeY + wingH, fx, fy, fx + fw, fy + fh, null)
        g.drawImage(copy, (36 * s).roundToInt(), edgeY, (36 * s).roundToInt() + wingW, edgeY + wingH, ix, fy, ix + fw, fy + fh, null)
        g.dispose()
        return copy
    }

    private fun modernSkinLayout(source: BufferedImage): BufferedImage {
        val image = BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB)
        image.createGraphics().apply {
            drawImage(source, 0, 0, null)
            for (r in LEGACY_LIMB_COPIES) drawImage(source, r[0], r[1], r[2], r[3], r[4], r[5], r[6], r[7], null)
            dispose()
        }
        return image
    }

    private fun normalizeSkinToPng(img: BufferedImage): ByteArray {
        val out = if (img.height == 32) modernSkinLayout(img) else img
        val baos = ByteArrayOutputStream()
        ImageIO.write(out, "png", baos)
        return baos.toByteArray()
    }

    private fun argbToRgba(image: BufferedImage): ByteArray {
        val w = image.width
        val h = image.height
        val rgba = ByteArray(w * h * 4)
        var i = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val argb = image.getRGB(x, y)
                rgba[i++] = ((argb ushr 16) and 0xFF).toByte()
                rgba[i++] = ((argb ushr 8) and 0xFF).toByte()
                rgba[i++] = (argb and 0xFF).toByte()
                rgba[i++] = ((argb ushr 24) and 0xFF).toByte()
            }
        }
        return rgba
    }

    private fun copyImage(src: BufferedImage): BufferedImage =
        BufferedImage(src.width, src.height, BufferedImage.TYPE_INT_ARGB).apply {
            createGraphics().apply { drawImage(src, 0, 0, null); dispose() }
        }

    private fun isGif(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte()

    private fun urlHash(url: String): String =
        Hashing.sha256().hashString(url, StandardCharsets.UTF_8).toString().take(32)

    internal fun isCapeRegistered(
        cape: DecodedCapeAnimation,
        isRegistered: (Identifier) -> Boolean,
    ): Boolean = cape.frames.isNotEmpty() && cape.frames.all(isRegistered)

    internal fun cachedSkinIfRegistered(
        cache: MutableMap<String, PreviewSkin>,
        hash: String,
        slim: Boolean,
        isRegistered: (Identifier) -> Boolean,
    ): PreviewSkin? {
        val cached = cache[hash] ?: return null
        if (isRegistered(skinTexturePath(hash))) {
            return if (cached.slim == slim) cached else PreviewSkin(cached.texture, slim).also { cache[hash] = it }
        }
        cache.remove(hash, cached)
        return null
    }

    internal fun cachedCapeIfRegistered(
        cache: MutableMap<String, DecodedCapeAnimation>,
        hash: String,
        isRegistered: (Identifier) -> Boolean,
    ): Identifier? {
        val cached = cache[hash] ?: return null
        if (isCapeRegistered(cached, isRegistered)) return cached.currentTexture()
        cache.remove(hash, cached)
        return null
    }

    internal inline fun <K, V> pruneStaleCacheEntries(
        cache: MutableMap<K, V>,
        crossinline isRegistered: (K, V) -> Boolean,
    ): Boolean = cache.entries.removeIf { (key, value) -> !isRegistered(key, value) }

    internal fun capeTextureLocation(hash: String, frame: Int): Identifier =
        Identifier.fromNamespaceAndPath(PolyPlusConstants.ID, "frost_cape/${hash}_$frame")

    internal fun skinTextureLocation(hash: String): Identifier =
        Identifier.fromNamespaceAndPath(PolyPlusConstants.ID, "frost_skin/$hash")

    internal fun skinTexturePath(hash: String): Identifier {
        //? if >= 1.21.10 {
        return Identifier.fromNamespaceAndPath(PolyPlusConstants.ID, "textures/frost_skin/$hash.png")
        //?} else {
        /*return skinTextureLocation(hash)
        *///?}
    }

    private fun loadLocalState() {
        runCatching {
            if (customCapesFile.isFile) {
                capes = FrostFirebaseConfig.JSON.decodeFromString(ListSerializer(FrostCustomCape.serializer()), customCapesFile.readText())
            }
        }
        runCatching {
            if (savedSkinsFile.isFile) {
                savedSkins = FrostFirebaseConfig.JSON.decodeFromString(ListSerializer(FrostCommunitySkin.serializer()), savedSkinsFile.readText())
            }
        }
        runCatching {
            if (wardrobeFile.isFile) {
                val save = FrostFirebaseConfig.JSON.decodeFromString(FrostWardrobeSave.serializer(), wardrobeFile.readText())
                equippedCapeId = save.equippedCapeId
                activeSkinUrl = save.activeSkinUrl
                activeSkinSlim = save.activeSkinSlim
                save.equippedCapeId?.let { id -> capes.firstOrNull { it.id == id }?.let { resolveCapeTexture(it.url) } }
                save.activeSkinUrl?.let { resolveSkin(it, save.activeSkinSlim) }
            }
        }
    }

    private fun saveLocalCapes() {
        runCatching {
            writeAtomically(customCapesFile, FrostFirebaseConfig.JSON.encodeToString(ListSerializer(FrostCustomCape.serializer()), capes))
        }
    }

    private fun saveLocalSkins() {
        runCatching {
            writeAtomically(savedSkinsFile, FrostFirebaseConfig.JSON.encodeToString(ListSerializer(FrostCommunitySkin.serializer()), savedSkins))
        }
    }

    private fun saveLocalWardrobeState() {
        runCatching {
            val save = FrostWardrobeSave(equippedCapeId, activeSkinUrl, activeSkinSlim, null)
            writeAtomically(wardrobeFile, FrostFirebaseConfig.JSON.encodeToString(FrostWardrobeSave.serializer(), save))
        }
    }

    private fun findChild(parent: Node?, name: String): Node? {
        if (parent == null) return null
        var c = parent.firstChild
        while (c != null) {
            if (c.nodeName == name) return c
            c = c.nextSibling
        }
        return null
    }

    private fun readIntAttr(node: Node, name: String, def: Int): Int =
        node.attributes?.getNamedItem(name)?.nodeValue?.toIntOrNull() ?: def

    private fun readStrAttr(node: Node, name: String, def: String): String =
        node.attributes?.getNamedItem(name)?.nodeValue ?: def

    private fun fsString(v: String) = buildJsonObject { put("stringValue", v) }
    private fun fsBool(v: Boolean) = buildJsonObject { put("booleanValue", v) }
    private fun fsInt(v: Long) = buildJsonObject { put("integerValue", v.toString()) }
    private fun fsNull() = buildJsonObject { put("nullValue", JsonNull) }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonObject)?.get("stringValue")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonObject)?.get("booleanValue")?.jsonPrimitive?.booleanOrNull

    private fun JsonObject.long(key: String): Long? {
        val field = this[key] as? JsonObject ?: return null
        return field["integerValue"]?.jsonPrimitive?.content?.toLongOrNull()
            ?: field["doubleValue"]?.jsonPrimitive?.content?.toDoubleOrNull()?.toLong()
    }
}
