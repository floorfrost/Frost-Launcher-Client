package org.polyfrost.polyplus.client.featured

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import net.fabricmc.loader.api.FabricLoader
import org.apache.logging.log4j.LogManager
import org.polyfrost.polyplus.client.PolyPlusClient
import org.polyfrost.polyplus.client.PolyPlusConfig
import org.polyfrost.polyplus.client.frost.FrostAuthService
import org.polyfrost.polyplus.client.frost.FrostFirebaseConfig
import org.polyfrost.polyplus.client.frost.FrostFirestoreRest
import org.polyfrost.polyplus.libs.ktor.client.request.get
import org.polyfrost.polyplus.libs.ktor.client.request.header
import org.polyfrost.polyplus.libs.ktor.client.statement.bodyAsText
import org.polyfrost.polyplus.libs.ktor.http.HttpHeaders
import org.polyfrost.polyplus.libs.ktor.http.isSuccess
import org.polyfrost.polyplus.privacy.LauncherEnvironment
import org.polyfrost.polyplus.privacy.PrivacyConsent
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

@Serializable
data class PartnerServerItem(
    val id: String = "",
    val name: String = "",
    val host: String = "",
    val port: Int = 25565,
    val enabled: Boolean = true,
    val description: String = "",
    val partnerBenefits: String = "",
    val updatedAt: Long = 0L,
)

@Serializable
data class PartnerServersPayload(
    val configured: Boolean = true,
    val updatedAt: Long = 0L,
    val servers: List<PartnerServerItem> = emptyList(),
)

object PartnerServersCodec {
    private const val PARTNER_OUTLINE_ARGB = 0xFFF59E0B.toInt()
    private const val DEFAULT_PARTNER_DESC =
        "Official Frost Launcher Partner SMP · Join for a FREE Frost Title & exclusive visual effect!"

    val DEFAULT_SERVERS: List<PartnerServerItem> = listOf(
        PartnerServerItem(
            id = "darksmp",
            name = "Dark SMP",
            host = "dark.mcwrite.net",
            port = 20024,
            enabled = true,
            description = DEFAULT_PARTNER_DESC,
            partnerBenefits = "Free Frost Title + exclusive visible effect",
        ),
    )

    fun decodeLauncherJson(raw: String): PartnerServersPayload? = runCatching {
        val obj = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), raw)
        parseJsonObject(obj)
    }.getOrNull()

    fun decodeFirestoreDocument(raw: String): PartnerServersPayload? = runCatching {
        val doc = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), raw)
        val fields = doc["fields"] as? JsonObject ?: return@runCatching null
        decodeFirestoreFields(fields)
    }.getOrNull()

    fun decodeFirestoreFields(fields: JsonObject): PartnerServersPayload? {
        val serversArr = ((fields["servers"] as? JsonObject)?.get("arrayValue") as? JsonObject)?.get("values") as? JsonArray
            ?: return null
        val configured = FrostFirestoreRest.bool(fields, "configured") ?: true
        val updatedAt = FrostFirestoreRest.long(fields, "updatedAt") ?: 0L
        val items = serversArr.mapIndexedNotNull { idx, el ->
            val itemFields = ((el as? JsonObject)?.get("mapValue") as? JsonObject)?.get("fields") as? JsonObject
                ?: return@mapIndexedNotNull null
            val name = FrostFirestoreRest.str(itemFields, "name")?.trim().orEmpty()
            val rawHost = FrostFirestoreRest.str(itemFields, "host")?.trim().orEmpty()
            val rawAddr = FrostFirestoreRest.str(itemFields, "address")?.trim().orEmpty()
            val resolvedHost = rawHost.ifEmpty { rawAddr.substringBefore(':') }
            val parsedPort = FrostFirestoreRest.long(itemFields, "port")?.toInt()
                ?: rawAddr.substringAfter(':', "").toIntOrNull()
                ?: 25565
            if (name.isEmpty() || resolvedHost.isEmpty()) return@mapIndexedNotNull null
            val enabled = FrostFirestoreRest.bool(itemFields, "enabled") ?: true
            val id = FrostFirestoreRest.str(itemFields, "id")?.trim().orEmpty()
                .ifEmpty { "partner-${idx + 1}-${resolvedHost.lowercase()}" }
            val description = FrostFirestoreRest.str(itemFields, "description")?.trim().orEmpty()
            val benefits = FrostFirestoreRest.str(itemFields, "partnerBenefits")?.trim().orEmpty()
            val itemUpdatedAt = FrostFirestoreRest.long(itemFields, "updatedAt") ?: updatedAt
            PartnerServerItem(
                id = id,
                name = name,
                host = resolvedHost,
                port = parsedPort.takeIf { it in 1..65535 } ?: 25565,
                enabled = enabled,
                description = description,
                partnerBenefits = benefits,
                updatedAt = itemUpdatedAt,
            )
        }
        return PartnerServersPayload(configured = configured, updatedAt = updatedAt, servers = items)
    }

    private fun parseJsonObject(obj: JsonObject): PartnerServersPayload? {
        val arr = obj["servers"] as? JsonArray ?: return null
        val configured = obj["configured"]?.jsonPrimitive?.booleanOrNull ?: true
        val updatedAt = obj["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0L
        val items = arr.mapIndexedNotNull { idx, element ->
            val item = element as? JsonObject ?: return@mapIndexedNotNull null
            val name = item["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val rawHost = item["host"]?.jsonPrimitive?.content?.trim().orEmpty()
            val rawAddr = item["address"]?.jsonPrimitive?.content?.trim().orEmpty()
            val resolvedHost = rawHost.ifEmpty { rawAddr.substringBefore(':') }
            val port = item["port"]?.jsonPrimitive?.intOrNull
                ?: rawAddr.substringAfter(':', "").toIntOrNull()
                ?: 25565
            if (name.isEmpty() || resolvedHost.isEmpty()) return@mapIndexedNotNull null
            val enabled = item["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
            val id = item["id"]?.jsonPrimitive?.content?.trim().orEmpty()
                .ifEmpty { "partner-${idx + 1}-${resolvedHost.lowercase()}" }
            val description = item["description"]?.jsonPrimitive?.content?.trim().orEmpty()
            val benefits = item["partnerBenefits"]?.jsonPrimitive?.content?.trim().orEmpty()
            val itemUpdatedAt = item["updatedAt"]?.jsonPrimitive?.longOrNull ?: updatedAt
            PartnerServerItem(
                id = id,
                name = name,
                host = resolvedHost,
                port = port.takeIf { it in 1..65535 } ?: 25565,
                enabled = enabled,
                description = description,
                partnerBenefits = benefits,
                updatedAt = itemUpdatedAt,
            )
        }
        return PartnerServersPayload(configured = configured, updatedAt = updatedAt, servers = items)
    }

    fun formatAddress(host: String, port: Int): String {
        val cleanHost = host.trim()
        val hostPart = if (':' in cleanHost && !cleanHost.startsWith("[")) "[$cleanHost]" else cleanHost
        return if (port in 1..65535 && port != 25565) "$hostPart:$port" else hostPart
    }

    @JvmOverloads
    fun toFeaturedServers(
        payload: PartnerServersPayload,
        hiddenPartnerAt: Map<String, Long> = emptyMap(),
    ): List<FeaturedServer> {
        val source = if (payload.configured) payload.servers else DEFAULT_SERVERS
        return source
            .filter { it.enabled && it.name.isNotBlank() && it.host.isNotBlank() }
            .mapIndexedNotNull { idx, item ->
                val cleanId = item.id.trim().ifEmpty { "partner-${idx + 1}" }
                val hiddenAt = hiddenPartnerAt[cleanId]
                val effectiveUpdatedAt = if (item.updatedAt > 0L) item.updatedAt else payload.updatedAt
                if (hiddenAt != null && effectiveUpdatedAt <= hiddenAt) return@mapIndexedNotNull null
                val cleanName = item.name.trim()
                val address = formatAddress(item.host, item.port)
                val desc = item.description.trim().ifEmpty { DEFAULT_PARTNER_DESC }
                val campaign = FeaturedCampaign(
                    campaignId = "partner-$cleanId",
                    startsAtMillis = 0L,
                    endsAtMillis = Long.MAX_VALUE,
                    title = cleanName,
                    description = desc,
                    ctaLabel = "Join $cleanName",
                    imageUrl = null,
                    dismissibleInMainMenu = false,
                    dismissibleInServerList = true,
                )
                FeaturedServer(
                    id = cleanId,
                    name = cleanName,
                    address = address,
                    outlineStyle = OutlineStyle.Solid(PARTNER_OUTLINE_ARGB),
                    featured = campaign,
                )
            }
    }
}

object FeaturedServers {
    private const val PARTNER_DOC_PATH = "ownerUpdates/partnerServers"
    private const val PARTNER_RTDB_PATH = "ownerUpdates/partnerServers.json"
    private const val SPONSORED_ORDER_REVISION = 2
    private const val LOCAL_POLL_INTERVAL_MS = 2_000L
    private const val REMOTE_REFRESH_INTERVAL_MS = 60_000L

    private val logger = LogManager.getLogger("PolyPlus/FeaturedServers")
    private val lock = Any()
    private val lastAttemptMillis = AtomicLong(0L)
    private val _state = MutableStateFlow(FeaturedServersSnapshot())
    @Volatile
    private var loaded = false
    @Volatile
    private var committed = FeaturedServersSnapshot()
    @Volatile
    private var activePayload = PartnerServersPayload(configured = false, updatedAt = 0L, servers = PartnerServersCodec.DEFAULT_SERVERS)
    @Volatile
    private var hiddenPartnerAt: Map<String, Long> = emptyMap()
    @Volatile
    private var sponsoredOrderSeed: Long? = null
    @Volatile
    private var lastLocalStamp = ""
    private var pollerJob: Job? = null
    private var refreshJob: Job? = null

    @JvmField
    val state: StateFlow<FeaturedServersSnapshot> = _state.asStateFlow()

    private val legacyPolyfrostCacheFile: File
        get() = File(FabricLoader.getInstance().gameDir.toFile(), "polyplus/featured_servers_cache.json")

    private val partnerCacheFile: File
        get() = File(FrostFirebaseConfig.dataDir(), "partner_servers_cache.json")

    private val dismissalFile: File
        get() = File(FabricLoader.getInstance().gameDir.toFile(), "polyplus/featured_server_dismissals.json")

    private val orderFile: File
        get() = File(FabricLoader.getInstance().gameDir.toFile(), "polyplus/featured_server_order.json")

    private fun allowed(): Boolean = PolyPlusConfig.sponsoredServers && PrivacyConsent.allowsOnlineServices()

    @JvmStatic
    fun warmUp() {
        ensureLoaded()
        startPoller()
        if (allowed()) {
            pollLocalHandoff()
            refresh(force = false)
        }
    }

    @JvmStatic
    fun applyConsent() {
        ensureLoaded()
        if (!allowed()) {
            val snapshot = synchronized(lock) {
                refreshJob?.cancel()
                commitLocked(
                    emptyList(),
                    0L,
                    committed.mainMenuDismissedCampaignIds,
                    committed.multiplayerDismissedCampaignIds,
                )
            }
            publish(snapshot)
            return
        }
        restoreCacheAndDefaults()
        pollLocalHandoff()
        refresh(force = true)
    }

    @JvmStatic
    fun refresh(force: Boolean = false) {
        ensureLoaded()
        if (!allowed()) return
        pollLocalHandoff()
        val now = System.currentTimeMillis()
        while (true) {
            val previous = lastAttemptMillis.get()
            if (!force && previous > 0L && now - previous < REMOTE_REFRESH_INTERVAL_MS) return
            if (lastAttemptMillis.compareAndSet(previous, now)) break
        }
        synchronized(lock) {
            if (!allowed() || refreshJob?.isActive == true) return
            refreshJob = launchRefresh()
        }
    }

    private fun startPoller() {
        if (pollerJob?.isActive == true) return
        pollerJob = PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            var elapsedMs = 0L
            while (isActive) {
                delay(LOCAL_POLL_INTERVAL_MS)
                if (!allowed()) continue
                pollLocalHandoff()
                elapsedMs += LOCAL_POLL_INTERVAL_MS
                if (elapsedMs >= REMOTE_REFRESH_INTERVAL_MS) {
                    elapsedMs = 0L
                    refresh(force = false)
                }
            }
        }
    }

    private fun launchRefresh(): Job =
        PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            try {
                val remote = fetchRemotePartnerServers()
                if (remote != null && allowed()) {
                    applyPayload(remote, persist = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (error: Exception) {
                logger.debug("Could not refresh partner servers; retaining active list", error)
            }
        }

    private suspend fun fetchRemotePartnerServers(): PartnerServersPayload? {
        val token = FrostAuthService.validToken()
        val resp = runCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.apiBase()}/api/partner-servers") {
                if (!token.isNullOrBlank()) {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
            }
        }.getOrNull() ?: return null
        if (!resp.status.isSuccess()) return null
        val body = runCatching { resp.bodyAsText() }.getOrNull().orEmpty()
        if (body.isBlank() || body == "null") return null
        return PartnerServersCodec.decodeLauncherJson(body)
    }

    @JvmStatic
    fun dismissMainMenu(campaignId: String) {
        if (campaignId.isBlank()) return
        ensureLoaded()
        val snapshot = synchronized(lock) {
            val current = committed
            if (campaignId in current.mainMenuDismissedCampaignIds) return
            if (!current.isMainMenuDismissible(campaignId)) return
            val mainMenuDismissed = current.mainMenuDismissedCampaignIds + campaignId
            val next = commitLocked(
                current.servers,
                current.expiresAtMillis,
                mainMenuDismissed,
                current.multiplayerDismissedCampaignIds,
            )
            persistDismissals(Dismissals(mainMenuDismissed, current.multiplayerDismissedCampaignIds, hiddenPartnerAt))
            next
        }
        publish(snapshot)
    }

    @JvmStatic
    @JvmOverloads
    fun dismissMultiplayer(dismissalKey: String, force: Boolean = false) {
        if (dismissalKey.isBlank()) return
        ensureLoaded()
        val snapshot = synchronized(lock) {
            val current = committed
            if (dismissalKey in current.multiplayerDismissedCampaignIds) return
            if (!force && !current.isMultiplayerDismissible(dismissalKey)) return
            val multiplayerDismissed = current.multiplayerDismissedCampaignIds + dismissalKey
            val next = commitLocked(
                current.servers,
                current.expiresAtMillis,
                current.mainMenuDismissedCampaignIds,
                multiplayerDismissed,
            )
            persistDismissals(Dismissals(current.mainMenuDismissedCampaignIds, multiplayerDismissed, hiddenPartnerAt))
            next
        }
        publish(snapshot)
    }

    @JvmStatic
    fun restoreMultiplayer(dismissalKey: String) {
        if (dismissalKey.isBlank()) return
        ensureLoaded()
        val snapshot = synchronized(lock) {
            val current = committed
            if (dismissalKey !in current.multiplayerDismissedCampaignIds) return
            val multiplayerDismissed = current.multiplayerDismissedCampaignIds - dismissalKey
            val next = commitLocked(
                current.servers,
                current.expiresAtMillis,
                current.mainMenuDismissedCampaignIds,
                multiplayerDismissed,
            )
            persistDismissals(Dismissals(current.mainMenuDismissedCampaignIds, multiplayerDismissed, hiddenPartnerAt))
            next
        }
        publish(snapshot)
    }

    @JvmStatic
    fun hidePartnerServer(serverId: String) {
        val cleanId = serverId.trim()
        if (cleanId.isEmpty()) return
        ensureLoaded()
        val snapshot = synchronized(lock) {
            val current = committed
            val item = activePayload.servers.firstOrNull { it.id == cleanId }
            val stamp = maxOf(System.currentTimeMillis(), item?.updatedAt ?: 0L, activePayload.updatedAt)
            val nextHidden = hiddenPartnerAt + (cleanId to stamp)
            hiddenPartnerAt = nextHidden
            val mapped = PartnerServersCodec.toFeaturedServers(activePayload, nextHidden)
            val next = commitLocked(
                mapped,
                current.expiresAtMillis,
                current.mainMenuDismissedCampaignIds,
                current.multiplayerDismissedCampaignIds,
            )
            persistDismissals(Dismissals(current.mainMenuDismissedCampaignIds, current.multiplayerDismissedCampaignIds, nextHidden))
            next
        }
        publish(snapshot)
    }

    @JvmStatic
    fun hidePartnerServerByAddress(address: String) {
        if (address.isBlank()) return
        val normalized = normalizeServerAddress(address)
        val server = snapshot().visibleServers()
            .firstOrNull { normalizeServerAddress(it.address) == normalized } ?: return
        hidePartnerServer(server.id)
    }

    @JvmStatic
    fun isMultiplayerRestorable(server: FeaturedServer): Boolean = snapshot().isMultiplayerRestorable(server)

    @JvmStatic
    fun isMultiplayerDismissible(dismissalKey: String): Boolean = snapshot().isMultiplayerDismissible(dismissalKey)

    @JvmStatic
    fun dismissMultiplayerByAddress(address: String) {
        if (address.isBlank()) return
        val normalized = normalizeServerAddress(address)
        val server = snapshot().visibleServers()
            .firstOrNull { normalizeServerAddress(it.address) == normalized } ?: return
        dismissMultiplayer(server.dismissalKey, force = true)
    }

    @JvmStatic
    fun iconUrl(serverId: String): String? = null

    internal fun iconUrl(catalogUrl: String, serverId: String): String {
        val id = URLEncoder.encode(serverId, StandardCharsets.UTF_8).replace("+", "%20")
        return "${catalogUrl.removeSuffix(".json")}/$id.png"
    }

    @JvmStatic
    fun snapshot(): FeaturedServersSnapshot {
        ensureLoaded()
        return committed
    }

    @JvmStatic
    fun revision(): Long = snapshot().revision

    private fun ensureLoaded() {
        if (loaded) return
        val initial = synchronized(lock) {
            if (loaded) return
            runCatching {
                if (legacyPolyfrostCacheFile.isFile) legacyPolyfrostCacheFile.delete()
            }
            val dismissals = runCatching {
                dismissalFile.takeIf(File::isFile)?.readText()?.let {
                    PolyPlusClient.JSON.decodeFromString(Dismissals.serializer(), it)
                }
            }.getOrNull() ?: Dismissals()
            hiddenPartnerAt = dismissals.hiddenPartnerAt
            sponsoredOrderSeed = loadOrCreateOrderSeed()
            val first = commitLocked(
                emptyList(),
                0L,
                dismissals.mainMenuCampaignIds,
                dismissals.multiplayerCampaignIds,
            )
            loaded = true
            first
        }
        publish(initial)
        if (allowed()) {
            restoreCacheAndDefaults()
            pollLocalHandoff()
        }
    }

    private fun restoreCacheAndDefaults() {
        val cached = runCatching {
            partnerCacheFile.takeIf(File::isFile)?.readText()?.let(PartnerServersCodec::decodeLauncherJson)
        }.getOrNull()
        val initialPayload = cached ?: PartnerServersPayload(
            configured = false,
            updatedAt = 0L,
            servers = PartnerServersCodec.DEFAULT_SERVERS,
        )
        applyPayload(initialPayload, persist = false)
    }

    private fun pollLocalHandoff() {
        val envJson = (System.getProperty("frost.partnerServers.json") ?: System.getenv("FROST_PARTNER_SERVERS_JSON"))
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val candidates = candidateHandoffFiles()
        val stamp = buildString {
            candidates.forEach { file ->
                if (file.isFile) append(file.absolutePath).append(':').append(file.lastModified()).append(':').append(file.length()).append(';')
            }
            if (envJson != null) append("env:").append(envJson.hashCode())
        }
        if (stamp.isEmpty() || stamp == lastLocalStamp) return
        lastLocalStamp = stamp

        var newest: PartnerServersPayload? = envJson?.let(PartnerServersCodec::decodeLauncherJson)
        for (file in candidates) {
            if (!file.isFile) continue
            val parsed = runCatching { PartnerServersCodec.decodeLauncherJson(file.readText()) }.getOrNull() ?: continue
            if (newest == null || parsed.updatedAt > newest.updatedAt || (parsed.configured && !newest.configured)) {
                newest = parsed
            }
        }
        if (newest != null) {
            applyPayload(newest, persist = true)
        }
    }

    private fun candidateHandoffFiles(): List<File> {
        val files = mutableListOf(
            File(FrostFirebaseConfig.dataDir(), "frost_partner_servers.json"),
            File("frost_partner_servers.json"),
        )
        val envFile = (System.getProperty("frost.partnerServers.file") ?: System.getenv("FROST_PARTNER_SERVERS_FILE"))
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (envFile != null) {
            files.add(0, File(envFile))
        }
        LauncherEnvironment.launcherDir?.let { files += File(it, "frost_partner_servers.json") }
        System.getenv("APPDATA")?.takeIf { it.isNotBlank() }?.let { appData ->
            files += File(appData, "Frost Launcher/frost_partner_servers.json")
            files += File(appData, "xmcl/frost_partner_servers.json")
        }
        System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { home ->
            files += File(home, ".frost/frost_partner_servers.json")
        }
        return files.distinctBy { it.absolutePath }
    }

    private fun applyPayload(candidate: PartnerServersPayload, persist: Boolean) {
        if (!allowed()) return
        val snapshot = synchronized(lock) {
            val current = activePayload
            val shouldAccept = when {
                candidate.updatedAt > current.updatedAt -> true
                candidate.updatedAt == current.updatedAt && candidate.configured && !current.configured -> true
                !current.configured && !candidate.configured && committed.servers.isEmpty() -> true
                candidate.updatedAt == current.updatedAt && candidate != current && candidate.configured -> true
                else -> false
            }
            if (!shouldAccept) return
            activePayload = candidate
            if (persist) persistPartnerCache(candidate)
            val mapped = PartnerServersCodec.toFeaturedServers(candidate, hiddenPartnerAt)
            commitLocked(
                mapped,
                Long.MAX_VALUE,
                committed.mainMenuDismissedCampaignIds,
                committed.multiplayerDismissedCampaignIds,
            )
        }
        publish(snapshot)
    }

    private fun publish(snapshot: FeaturedServersSnapshot) {
        _state.update { current -> if (snapshot.revision > current.revision) snapshot else current }
    }

    private fun commitLocked(
        servers: List<FeaturedServer>,
        expiresAtMillis: Long,
        mainMenuDismissed: Set<String>,
        multiplayerDismissed: Set<String>,
    ): FeaturedServersSnapshot {
        val snapshot = FeaturedServersSnapshot(
            servers.toList(),
            mainMenuDismissed.toSet(),
            multiplayerDismissed.toSet(),
            expiresAtMillis,
            committed.revision + 1,
            sponsoredOrderSeed,
        )
        committed = snapshot
        return snapshot
    }

    private fun persistPartnerCache(payload: PartnerServersPayload) = runCatching {
        partnerCacheFile.parentFile?.mkdirs()
        partnerCacheFile.writeText(
            FrostFirebaseConfig.JSON.encodeToString(PartnerServersPayload.serializer(), payload),
        )
    }.onFailure { logger.warn("Could not persist partner-server cache", it) }

    private fun loadOrCreateOrderSeed(): Long {
        runCatching {
            orderFile.takeIf(File::isFile)?.readText()?.let {
                PolyPlusClient.JSON.decodeFromString(SponsoredOrder.serializer(), it)
            }
        }.getOrNull()?.takeIf { it.revision >= SPONSORED_ORDER_REVISION }?.let { return it.seed }
        val seed = SecureRandom().nextLong()
        runCatching {
            orderFile.parentFile?.mkdirs()
            orderFile.writeText(
                PolyPlusClient.JSON.encodeToString(SponsoredOrder.serializer(), SponsoredOrder(seed, SPONSORED_ORDER_REVISION)),
            )
        }.onFailure { logger.warn("Could not persist partner-server order", it) }
        return seed
    }

    private fun persistDismissals(dismissals: Dismissals) = runCatching {
        dismissalFile.parentFile?.mkdirs()
        dismissalFile.writeText(PolyPlusClient.JSON.encodeToString(Dismissals.serializer(), dismissals))
    }.onFailure { logger.warn("Could not persist partner-server dismissals", it) }

    @Serializable
    private data class SponsoredOrder(val seed: Long, val revision: Int = 1)

    @Serializable
    private data class Dismissals(
        @SerialName("main_menu_campaign_ids") val mainMenuCampaignIds: Set<String> = emptySet(),
        @SerialName("multiplayer_campaign_ids") val multiplayerCampaignIds: Set<String> = emptySet(),
        @SerialName("hidden_partner_at") val hiddenPartnerAt: Map<String, Long> = emptyMap(),
    )
}

object FeaturedServerCachePolicy {
    const val CACHE_TTL_MILLIS: Long = 24L * 60L * 60L * 1_000L
    const val REFRESH_INTERVAL_MILLIS: Long = 15L * 60L * 1_000L

    fun expiresAt(fetchedAtMillis: Long): Long = fetchedAtMillis + CACHE_TTL_MILLIS

    fun isFresh(fetchedAtMillis: Long, nowMillis: Long): Boolean =
        nowMillis >= fetchedAtMillis && nowMillis < expiresAt(fetchedAtMillis)

    fun shouldRefresh(lastAttemptMillis: Long, nowMillis: Long, force: Boolean): Boolean =
        force || lastAttemptMillis == 0L || nowMillis - lastAttemptMillis >= REFRESH_INTERVAL_MILLIS
}
