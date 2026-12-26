package org.polyfrost.polyplus.client.frost

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.apache.logging.log4j.LogManager
import org.polyfrost.polyplus.client.PolyPlusClient
import org.polyfrost.polyplus.client.cosmetics.colors.writeAtomically
import org.polyfrost.polyplus.client.featured.FeaturedServers
import org.polyfrost.polyplus.client.social.SocialOverlay
import org.polyfrost.polyplus.client.utils.ClientPlatform
import org.polyfrost.polyplus.client.utils.runSuspendCatching
import org.polyfrost.polyplus.privacy.LauncherEnvironment
import org.polyfrost.polyplus.libs.ktor.client.request.get
import org.polyfrost.polyplus.libs.ktor.client.request.parameter
import org.polyfrost.polyplus.libs.ktor.client.request.post
import org.polyfrost.polyplus.libs.ktor.client.request.setBody
import org.polyfrost.polyplus.libs.ktor.client.statement.bodyAsText
import org.polyfrost.polyplus.libs.ktor.http.ContentType
import org.polyfrost.polyplus.libs.ktor.http.contentType
import org.polyfrost.polyplus.libs.ktor.http.isSuccess
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

@Serializable
data class FrostSession(
    val uid: String,
    val email: String,
    val displayName: String,
    val idToken: String,
    val refreshToken: String,
    val expiresAtMs: Long,
)

object FrostAuthService {
    private val LOGGER = LogManager.getLogger("Frost/Auth")
    private val tokenMutex = Mutex()
    private val initialized = AtomicBoolean(false)
    @Volatile
    private var explicitSignOut = false
    private val sessionFile: File get() = File(FrostFirebaseConfig.dataDir(), "frost_auth.json")

    var session by mutableStateOf<FrostSession?>(null)
        private set

    var initializing by mutableStateOf(false)
        private set

    var busy by mutableStateOf(false)
        private set

    var authError by mutableStateOf<String?>(null)

    private val _sessionFlow = MutableStateFlow<FrostSession?>(null)
    val sessionFlow = _sessionFlow.asStateFlow()

    val isSignedIn: Boolean get() = session != null
    val uid: String? get() = session?.uid
    val friendCode: String get() = deriveFriendCode(session?.uid)

    fun deriveFriendCode(uid: String?): String =
        uid?.trim()?.take(8)?.uppercase().orEmpty()

    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        val saved = readInitialSession() ?: return
        activateSavedSession(saved)
    }

    fun tryAutoSignIn(): Boolean {
        if (isSignedIn || initializing || explicitSignOut) return false
        val saved = readInitialSession() ?: return false
        activateSavedSession(saved)
        return true
    }

    private fun activateSavedSession(saved: FrostSession) {
        initializing = true
        if (saved.uid.isNotBlank() && saved.idToken.isNotBlank()) {
            updateSession(saved, persist = false)
        }
        registerShutdownPresence()
        PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            try {
                val active = resolveValidSession(saved) ?: return@launch
                updateSession(active, persist = true)
                syncProfileAndPresence(active)
                FrostCosmeticsService.onSignedIn()
                FrostSocialService.onSignedIn()
                FeaturedServers.refresh(force = true)
            } finally {
                initializing = false
            }
        }
    }

    private suspend fun resolveValidSession(candidate: FrostSession): FrostSession? {
        var active = candidate
        if (active.idToken.isBlank() || active.expiresAtMs - System.currentTimeMillis() <= 60_000L) {
            val token = if (active.refreshToken.isNotBlank()) refreshTokenLocked(active) else null
            if (token == null) {
                LOGGER.warn("Saved/launcher Frost session could not be refreshed")
                return null
            }
            active = session ?: active.copy(idToken = token, expiresAtMs = System.currentTimeMillis() + 3_500_000L)
        }
        if (active.uid.isBlank() || active.displayName.isBlank()) {
            active = enrichFromLookup(active)
        }
        return active.takeIf { it.uid.isNotBlank() && it.idToken.isNotBlank() }
    }

    suspend fun signIn(email: String, password: String): Result<FrostSession> = withContext(Dispatchers.IO) {
        val cleanEmail = email.trim()
        if (cleanEmail.isEmpty() || password.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Enter your Frost email and password."))
        }
        explicitSignOut = false
        busy = true
        authError = null
        try {
            val payload = buildJsonObject {
                put("email", cleanEmail)
                put("password", password)
                put("returnSecureToken", true)
            }.toString()
            val response = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.AUTH_BASE}/accounts:signInWithPassword") {
                parameter("key", FrostFirebaseConfig.API_KEY)
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            val text = response.bodyAsText()
            if (!response.status.isSuccess()) {
                val msg = extractFirebaseError(text)
                authError = msg
                return@withContext Result.failure(IllegalStateException(msg))
            }
            val obj = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), text)
            val newUid = obj["localId"]?.jsonPrimitive?.content.orEmpty()
            val idToken = obj["idToken"]?.jsonPrimitive?.content.orEmpty()
            val refreshToken = obj["refreshToken"]?.jsonPrimitive?.content.orEmpty()
            val expiresIn = obj["expiresIn"]?.jsonPrimitive?.content?.toLongOrNull() ?: 3600L
            val resolvedName = fetchFrostDisplayName(newUid, idToken)
                ?: obj["displayName"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: cleanEmail.substringBefore('@')
            val next = FrostSession(
                uid = newUid,
                email = obj["email"]?.jsonPrimitive?.content ?: cleanEmail,
                displayName = resolvedName,
                idToken = idToken,
                refreshToken = refreshToken,
                expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L,
            )
            updateSession(next, persist = true)
            registerShutdownPresence()
            syncProfileAndPresence(next)
            FrostCosmeticsService.onSignedIn()
            FrostSocialService.onSignedIn()
            FeaturedServers.refresh(force = true)
            Result.success(next)
        } catch (t: Throwable) {
            val msg = t.message ?: "Could not sign in to Frost."
            authError = msg
            Result.failure(t)
        } finally {
            busy = false
        }
    }

    suspend fun signUp(email: String, password: String, displayName: String): Result<FrostSession> = withContext(Dispatchers.IO) {
        val cleanEmail = email.trim()
        val cleanName = displayName.trim().ifEmpty { cleanEmail.substringBefore('@') }
        if (cleanEmail.isEmpty() || password.length < 6) {
            return@withContext Result.failure(IllegalArgumentException("Enter a valid email and a password with at least 6 characters."))
        }
        explicitSignOut = false
        busy = true
        authError = null
        try {
            val payload = buildJsonObject {
                put("email", cleanEmail)
                put("password", password)
                put("returnSecureToken", true)
            }.toString()
            val response = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.AUTH_BASE}/accounts:signUp") {
                parameter("key", FrostFirebaseConfig.API_KEY)
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            val text = response.bodyAsText()
            if (!response.status.isSuccess()) {
                val msg = extractFirebaseError(text)
                authError = msg
                return@withContext Result.failure(IllegalStateException(msg))
            }
            val obj = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), text)
            val newUid = obj["localId"]?.jsonPrimitive?.content.orEmpty()
            val idToken = obj["idToken"]?.jsonPrimitive?.content.orEmpty()
            val refreshToken = obj["refreshToken"]?.jsonPrimitive?.content.orEmpty()
            val expiresIn = obj["expiresIn"]?.jsonPrimitive?.content?.toLongOrNull() ?: 3600L

            runSuspendCatching {
                val updatePayload = buildJsonObject {
                    put("idToken", idToken)
                    put("displayName", cleanName)
                    put("returnSecureToken", false)
                }.toString()
                PolyPlusClient.HTTP.post("${FrostFirebaseConfig.AUTH_BASE}/accounts:update") {
                    parameter("key", FrostFirebaseConfig.API_KEY)
                    contentType(ContentType.Application.Json)
                    setBody(updatePayload)
                }
            }

            val next = FrostSession(
                uid = newUid,
                email = cleanEmail,
                displayName = cleanName,
                idToken = idToken,
                refreshToken = refreshToken,
                expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L,
            )
            updateSession(next, persist = true)
            registerShutdownPresence()
            syncProfileAndPresence(next)
            FrostCosmeticsService.onSignedIn()
            FrostSocialService.onSignedIn()
            FeaturedServers.refresh(force = true)
            Result.success(next)
        } catch (t: Throwable) {
            val msg = t.message ?: "Could not create Frost account."
            authError = msg
            Result.failure(t)
        } finally {
            busy = false
        }
    }

    fun signOut() {
        explicitSignOut = true
        val prev = session
        updateSession(null, persist = true)
        FrostSocialService.onSignedOut()
        FrostCosmeticsService.onSignedOut()
        if (prev != null) {
            PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
                runSuspendCatching {
                    val token = if (prev.expiresAtMs > System.currentTimeMillis()) prev.idToken else null
                    if (token != null) setOnlinePresence(prev.uid, token, online = false)
                }
            }
        }
    }

    suspend fun validToken(): String? {
        val current = session ?: return null
        if (current.expiresAtMs - System.currentTimeMillis() > 60_000L) return current.idToken
        return tokenMutex.withLock {
            val latest = session ?: return@withLock null
            if (latest.expiresAtMs - System.currentTimeMillis() > 60_000L) return@withLock latest.idToken
            refreshTokenLocked(latest)
        }
    }

    suspend fun setOnlineStatus(online: Boolean) {
        val current = session ?: return
        val token = validToken() ?: return
        withContext(Dispatchers.IO) { setOnlinePresence(current.uid, token, online) }
    }

    private suspend fun refreshTokenLocked(current: FrostSession): String? = withContext(Dispatchers.IO) {
        val response = runSuspendCatching {
            val body = buildJsonObject {
                put("grant_type", "refresh_token")
                put("refresh_token", current.refreshToken)
            }.toString()
            PolyPlusClient.HTTP.post(FrostFirebaseConfig.SECURE_TOKEN_BASE) {
                parameter("key", FrostFirebaseConfig.API_KEY)
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }.getOrNull() ?: return@withContext null

        val text = runSuspendCatching { response.bodyAsText() }.getOrNull().orEmpty()
        if (!response.status.isSuccess()) {
            LOGGER.warn("Frost session token refresh failed ({}): signing out", response.status)
            if (response.status.value == 400 || response.status.value == 401) {
                updateSession(null, persist = true)
                FrostSocialService.onSignedOut()
            }
            return@withContext null
        }

        val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), text) }.getOrNull()
            ?: return@withContext null
        val newIdToken = obj["id_token"]?.jsonPrimitive?.content ?: return@withContext null
        val newRefresh = obj["refresh_token"]?.jsonPrimitive?.content ?: current.refreshToken
        val expiresIn = obj["expires_in"]?.jsonPrimitive?.content?.toLongOrNull() ?: 3600L
        val refreshed = current.copy(
            idToken = newIdToken,
            refreshToken = newRefresh,
            expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L,
        )
        updateSession(refreshed, persist = true)
        newIdToken
    }

    private suspend fun enrichFromLookup(current: FrostSession): FrostSession {
        val lookup = lookupAccountInfo(current.idToken)
        val resolvedUid = current.uid.ifBlank { lookup?.first.orEmpty() }
        val resolvedEmail = current.email.ifBlank { lookup?.second.orEmpty() }
        val profileName = resolvedUid.takeIf { it.isNotBlank() }?.let { fetchFrostDisplayName(it, current.idToken) }
        val resolvedName = current.displayName.ifBlank {
            profileName ?: lookup?.third?.takeIf { it.isNotBlank() } ?: resolvedEmail.substringBefore('@').ifBlank { "Player" }
        }
        return current.copy(uid = resolvedUid, email = resolvedEmail, displayName = resolvedName)
    }

    private suspend fun lookupAccountInfo(idToken: String): Triple<String, String, String>? = runSuspendCatching {
        val payload = buildJsonObject { put("idToken", idToken) }.toString()
        val resp = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.AUTH_BASE}/accounts:lookup") {
            parameter("key", FrostFirebaseConfig.API_KEY)
            contentType(ContentType.Application.Json)
            setBody(payload)
        }
        if (!resp.status.isSuccess()) return@runSuspendCatching null
        val obj = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText())
        val user = (obj["users"] as? JsonArray)?.firstOrNull()?.jsonObject ?: return@runSuspendCatching null
        Triple(
            user["localId"]?.jsonPrimitive?.content.orEmpty(),
            user["email"]?.jsonPrimitive?.content.orEmpty(),
            user["displayName"]?.jsonPrimitive?.content.orEmpty(),
        )
    }.getOrNull()

    private suspend fun fetchFrostDisplayName(uid: String, idToken: String): String? {
        val fsDoc = FrostFirestoreRest.getDoc("frostUsers/$uid", idToken)
        val fsName = FrostFirestoreRest.str(fsDoc?.fields, "displayName")?.takeIf { it.isNotBlank() }
        if (fsName != null) return fsName
        return runSuspendCatching {
            val resp = PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/frostUsers/$uid.json") {
                parameter("auth", idToken)
            }
            if (!resp.status.isSuccess()) return@runSuspendCatching null
            val obj = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText())
            obj["displayName"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private suspend fun syncProfileAndPresence(active: FrostSession) {
        runSuspendCatching {
            val now = System.currentTimeMillis()
            val mcName = runCatching { ClientPlatform.localPlayerName() }.getOrDefault("")
            val mcUuid = runCatching { ClientPlatform.localPlayerUuid().toString() }.getOrDefault("")
            val fields = buildJsonObject {
                put("uid", FrostFirestoreRest.fsString(active.uid))
                put("displayName", FrostFirestoreRest.fsString(active.displayName))
                put("displayNameLower", FrostFirestoreRest.fsString(active.displayName.lowercase()))
                put("email", FrostFirestoreRest.fsString(active.email))
                put("emailLower", FrostFirestoreRest.fsString(active.email.lowercase()))
                put("friendCode", FrostFirestoreRest.fsString(deriveFriendCode(active.uid)))
                if (mcName.isNotBlank()) put("mcUsername", FrostFirestoreRest.fsString(mcName))
                if (mcUuid.isNotBlank()) put("mcUuid", FrostFirestoreRest.fsString(mcUuid))
                put("online", FrostFirestoreRest.fsBool(true))
                put("lastSeen", FrostFirestoreRest.fsLong(now))
                put("updatedAt", FrostFirestoreRest.fsLong(now))
            }
            val mask = buildList {
                add("uid")
                add("displayName")
                add("displayNameLower")
                add("email")
                add("emailLower")
                add("friendCode")
                if (mcName.isNotBlank()) add("mcUsername")
                if (mcUuid.isNotBlank()) add("mcUuid")
                add("online")
                add("lastSeen")
                add("updatedAt")
            }
            FrostFirestoreRest.patchDoc("frostUsers/${active.uid}", fields, mask, active.idToken)
        }
    }

    private suspend fun setOnlinePresence(uid: String, token: String, online: Boolean) {
        runSuspendCatching {
            val now = System.currentTimeMillis()
            val fields = buildJsonObject {
                put("uid", FrostFirestoreRest.fsString(uid))
                put("online", FrostFirestoreRest.fsBool(online))
                put("lastSeen", FrostFirestoreRest.fsLong(now))
            }
            FrostFirestoreRest.patchDoc(
                "frostUsers/$uid",
                fields,
                listOf("uid", "online", "lastSeen"),
                token,
            )
        }
    }

    private val shutdownRegistered = AtomicBoolean(false)
    private fun registerShutdownPresence() {
        if (!shutdownRegistered.compareAndSet(false, true)) return
        Runtime.getRuntime().addShutdownHook(Thread({
            val active = session ?: return@Thread
            runCatching {
                runBlocking {
                    setOnlinePresence(active.uid, active.idToken, online = false)
                }
            }
        }, "Frost-PresenceShutdown"))
    }

    private fun updateSession(next: FrostSession?, persist: Boolean) {
        session = next
        _sessionFlow.value = next
        if (!persist) return
        runCatching {
            if (next == null) {
                sessionFile.delete()
            } else {
                writeAtomically(sessionFile, FrostFirebaseConfig.JSON.encodeToString(FrostSession.serializer(), next))
            }
        }
    }

    private fun readInitialSession(): FrostSession? {
        val envSession = readEnvOrPropertySession()
        if (envSession != null) return envSession
        for (candidate in candidateSessionFiles()) {
            val loaded = runCatching {
                if (candidate.isFile) parseSessionJson(candidate.readText()) else null
            }.getOrNull()
            if (loaded != null) return loaded
        }
        return null
    }

    internal fun readEnvOrPropertySession(): FrostSession? {
        val refreshToken = (System.getProperty("frost.auth.refreshToken") ?: System.getenv("FROST_AUTH_REFRESH_TOKEN"))?.trim().orEmpty()
        val idToken = (System.getProperty("frost.auth.idToken") ?: System.getenv("FROST_AUTH_ID_TOKEN"))?.trim().orEmpty()
        if (refreshToken.isEmpty() && idToken.isEmpty()) return null
        val uid = (System.getProperty("frost.auth.uid") ?: System.getenv("FROST_AUTH_UID"))?.trim().orEmpty()
        val email = (System.getProperty("frost.auth.email") ?: System.getenv("FROST_AUTH_EMAIL"))?.trim().orEmpty()
        val displayName = (System.getProperty("frost.auth.displayName") ?: System.getenv("FROST_AUTH_NAME"))?.trim()
            .orEmpty()
            .ifEmpty { email.substringBefore('@') }
        val expiresAtMs = (System.getProperty("frost.auth.expiresAtMs") ?: System.getenv("FROST_AUTH_EXPIRES_AT"))
            ?.trim()?.toLongOrNull() ?: 0L
        if (uid.isEmpty() && refreshToken.isEmpty()) return null
        return FrostSession(
            uid = uid,
            email = email,
            displayName = displayName,
            idToken = idToken,
            refreshToken = refreshToken,
            expiresAtMs = expiresAtMs,
        )
    }

    internal fun parseSessionJson(raw: String): FrostSession? = runCatching {
        val obj = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), raw)
        val uid = (obj["uid"] ?: obj["localId"])?.jsonPrimitive?.content?.trim().orEmpty()
        val email = obj["email"]?.jsonPrimitive?.content?.trim().orEmpty()
        val displayName = obj["displayName"]?.jsonPrimitive?.content?.trim().orEmpty().ifEmpty { email.substringBefore('@') }
        val idToken = (obj["idToken"] ?: obj["id_token"])?.jsonPrimitive?.content?.trim().orEmpty()
        val refreshToken = (obj["refreshToken"] ?: obj["refresh_token"])?.jsonPrimitive?.content?.trim().orEmpty()
        val expiresAtMs = (obj["expiresAtMs"] ?: obj["expiresAt"])?.jsonPrimitive?.longOrNull ?: 0L
        if (refreshToken.isEmpty() && (uid.isEmpty() || idToken.isEmpty())) return@runCatching null
        FrostSession(
            uid = uid,
            email = email,
            displayName = displayName,
            idToken = idToken,
            refreshToken = refreshToken,
            expiresAtMs = expiresAtMs,
        )
    }.getOrNull()

    private fun candidateSessionFiles(): List<File> {
        val files = mutableListOf(
            sessionFile,
            File("Frost Launcher Client", "frost_auth.json"),
            File("frost_auth.json"),
            File("config", "polyplus/frost_auth.json"),
        )
        LauncherEnvironment.launcherDir?.let { files += File(it, "frost_auth.json") }
        System.getenv("APPDATA")?.takeIf { it.isNotBlank() }?.let { appData ->
            files += File(appData, "xmcl/frost_auth.json")
            files += File(appData, "Frost Launcher/frost_auth.json")
            files += File(appData, "frost-launcher/frost_auth.json")
        }
        System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { home ->
            files += File(home, ".frost/frost_auth.json")
        }
        return files.distinctBy { it.absolutePath }
    }

    private fun extractFirebaseError(raw: String): String {
        val code = runCatching {
            val obj = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), raw)
            (obj["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.content.orEmpty()
        }.getOrDefault("")
        return when {
            "INVALID_LOGIN_CREDENTIALS" in code || "INVALID_PASSWORD" in code || "EMAIL_NOT_FOUND" in code ->
                "Incorrect email or password."
            "EMAIL_EXISTS" in code -> "An account with this email already exists."
            "WEAK_PASSWORD" in code -> "Password must be at least 6 characters."
            "INVALID_EMAIL" in code -> "Enter a valid email address."
            "TOO_MANY_ATTEMPTS" in code -> "Too many attempts. Try again in a few minutes."
            code.isNotBlank() -> code
            else -> "Authentication failed."
        }
    }
}
