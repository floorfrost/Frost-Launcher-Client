package org.polyfrost.polyplus.client.map

//? if > 1.8.9 {
import kotlinx.serialization.Serializable
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.Level
import net.minecraft.world.level.storage.LevelResource
import org.apache.logging.log4j.LogManager
import org.polyfrost.oneconfig.api.config.v1.ConfigManager
import org.polyfrost.polyplus.PolyPlusConstants
import org.polyfrost.polyplus.client.PolyPlusClient
import org.polyfrost.polyplus.client.lobby.LobbyScene
import org.polyfrost.polyplus.client.network.p2p.P2PSessionManager
import org.polyfrost.polyplus.client.social.SessionsRepository
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@Serializable
data class FrostWaypoint(
    val id: String,
    val name: String,
    val x: Int,
    val y: Int,
    val z: Int,
    val dimension: String,
    val colorRgb: Int,
    val icon: String = FrostWaypointIcons.DEFAULT_ID,
    val enabled: Boolean = true,
    val beam: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
)

@Serializable
data class FrostWaypointFile(
    val worldKey: String,
    val displayName: String = "",
    val waypoints: List<FrostWaypoint> = emptyList(),
)

data class FrostWorldKey(
    val id: String,
    val displayName: String,
    val dimension: String,
)

object FrostWorldIdentity {
    fun current(mc: Minecraft = Minecraft.getInstance()): FrostWorldKey? {
        val level = mc.level ?: return null
        if (mc.player == null || LobbyScene.terrainActive()) return null
        val dim = dimensionId(level)
        val integrated = mc.singleplayerServer
        if (mc.hasSingleplayerServer() && integrated != null) {
            val rootPath = runCatching { integrated.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize() }.getOrNull()
            val folder = rootPath?.fileName?.toString()?.takeIf { it.isNotBlank() } ?: integrated.worldData.levelName
            val hashSource = rootPath?.toString() ?: folder
            val key = "sp_${sanitize(folder)}_${shortHash(hashSource)}"
            val label = integrated.worldData.levelName.ifBlank { folder }
            return FrostWorldKey(key, label, dim)
        }
        val server = mc.currentServer ?: return null
        val rawIp = server.ip.trim()
        if (rawIp == P2PSessionManager.P2P_PLACEHOLDER_IP) {
            val joined = P2PSessionManager.joinedSessionId
            val host = joined?.let { id ->
                SessionsRepository.incomingInvites.value.firstOrNull { it.sessionId == id }?.sender
            } ?: joined ?: "friend"
            return FrostWorldKey(
                id = "p2p_${sanitize(host)}_${shortHash(host)}",
                displayName = server.name.takeIf { it.isNotBlank() } ?: "Hosted World",
                dimension = dim,
            )
        }
        if (server.isRealm) {
            val realmKey = "${server.name}|$rawIp"
            return FrostWorldKey(
                id = "realm_${sanitize(server.name)}_${shortHash(realmKey)}",
                displayName = server.name.takeIf { it.isNotBlank() } ?: "Minecraft Realms",
                dimension = dim,
            )
        }
        val normalizedIp = rawIp.lowercase(Locale.ROOT)
        val label = server.name.takeIf { it.isNotBlank() } ?: rawIp.ifBlank { "Multiplayer Server" }
        return FrostWorldKey(
            id = "mp_${sanitize(normalizedIp)}_${shortHash(normalizedIp)}",
            displayName = label,
            dimension = dim,
        )
    }

    fun dimensionId(level: ClientLevel): String = when (level.dimension()) {
        Level.OVERWORLD -> "minecraft:overworld"
        Level.NETHER -> "minecraft:the_nether"
        Level.END -> "minecraft:the_end"
        else -> {
            //? if >= 1.21.11 {
            level.dimension().identifier().toString()
            //?} else {
            /*level.dimension().location().toString()
            *///?}
        }
    }

    fun dimensionLabel(dim: String): String = when (dim) {
        "minecraft:overworld" -> "Overworld"
        "minecraft:the_nether" -> "The Nether"
        "minecraft:the_end" -> "The End"
        else -> dim.substringAfter(':').replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    fun sanitize(raw: String): String {
        val sb = StringBuilder()
        for (ch in raw) {
            if ((ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '_' || ch == '-') {
                sb.append(ch)
            } else if (sb.isEmpty() || sb[sb.length - 1] != '_') {
                sb.append('_')
            }
            if (sb.length >= 36) break
        }
        return sb.toString().trim('_').ifEmpty { "world" }
    }

    private fun shortHash(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))
        return bytes.take(6).joinToString("") { "%02x".format(it) }
    }
}

object FrostWaypointStore {
    private val LOGGER = LogManager.getLogger("PolyPlus/FrostWaypoints")

    val PRESET_COLORS = intArrayOf(
        0x38BDF8, // Frost Cyan
        0x22C55E, // Emerald
        0xF59E0B, // Amber
        0xEF4444, // Crimson
        0xA855F7, // Amethyst
        0xEC4899, // Rose
        0x14B8A6, // Teal
        0xF97316, // Tangerine
        0xEAB308, // Gold
        0x6366F1, // Indigo
    )

    @Volatile
    internal var baseDirOverride: Path? = null

    @Volatile
    internal var worldOverride: FrostWorldKey? = null

    private var activeWorldId: String? = null
    private var activeDisplayName: String = ""
    private val items = CopyOnWriteArrayList<FrostWaypoint>()
    private var colorCursor = 0

    @Volatile
    var revision: Int = 0
        private set

    fun syncWorld(world: FrostWorldKey?): FrostWorldKey? {
        if (world == null) {
            if (activeWorldId != null) {
                activeWorldId = null
                activeDisplayName = ""
                items.clear()
                revision++
            }
            return null
        }
        if (world.id != activeWorldId) {
            loadWorld(world)
        } else if (world.displayName.isNotBlank() && activeDisplayName != world.displayName) {
            activeDisplayName = world.displayName
        }
        return world
    }

    fun currentWorld(): FrostWorldKey? = syncWorld(worldOverride ?: FrostWorldIdentity.current())

    fun allInCurrentWorld(): List<FrostWaypoint> {
        currentWorld() ?: return emptyList()
        return items.toList()
    }

    fun inCurrentDimension(): List<FrostWaypoint> {
        val world = currentWorld() ?: return emptyList()
        return items.filter { it.dimension == world.dimension }
    }

    fun visibleInCurrentDimension(): List<FrostWaypoint> {
        val world = currentWorld() ?: return emptyList()
        return items.filter { it.enabled && it.dimension == world.dimension }
    }

    fun add(
        name: String,
        x: Int,
        y: Int,
        z: Int,
        colorRgb: Int = nextPresetColor(),
        icon: String = FrostWaypointIcons.DEFAULT_ID,
        dimension: String? = null,
        beam: Boolean = true,
    ): FrostWaypoint? {
        val world = currentWorld() ?: return null
        val targetDim = dimension ?: world.dimension
        val cleanName = name.trim().ifEmpty { nextAutoName(targetDim) }
        val created = FrostWaypoint(
            id = UUID.randomUUID().toString(),
            name = cleanName,
            x = x,
            y = y,
            z = z,
            dimension = targetDim,
            colorRgb = colorRgb and 0xFFFFFF,
            icon = FrostWaypointIcons.normalize(icon),
            enabled = true,
            beam = beam,
            createdAt = System.currentTimeMillis(),
        )
        items.add(created)
        revision++
        saveLocked()
        return created
    }

    fun update(updated: FrostWaypoint): Boolean {
        currentWorld() ?: return false
        val idx = items.indexOfFirst { it.id == updated.id }
        if (idx < 0) return false
        items[idx] = updated.copy(
            name = updated.name.trim().ifEmpty { "Waypoint" },
            colorRgb = updated.colorRgb and 0xFFFFFF,
            icon = FrostWaypointIcons.normalize(updated.icon),
        )
        revision++
        saveLocked()
        return true
    }

    fun toggle(id: String): FrostWaypoint? {
        currentWorld() ?: return null
        val idx = items.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val next = items[idx].let { it.copy(enabled = !it.enabled) }
        items[idx] = next
        revision++
        saveLocked()
        return next
    }

    fun remove(id: String): Boolean {
        currentWorld() ?: return false
        val removed = items.removeIf { it.id == id }
        if (removed) {
            revision++
            saveLocked()
        }
        return removed
    }

    fun nextPresetColor(): Int {
        val color = PRESET_COLORS[Math.floorMod(colorCursor++, PRESET_COLORS.size)]
        return color
    }

    fun nextAutoName(dimension: String? = currentWorld()?.dimension): String {
        val count = if (dimension == null) items.size else items.count { it.dimension == dimension }
        return "Waypoint #${count + 1}"
    }

    @Synchronized
    private fun loadWorld(world: FrostWorldKey) {
        activeWorldId = world.id
        activeDisplayName = world.displayName
        items.clear()
        val file = storeFile(world.id)
        if (Files.isRegularFile(file)) {
            runCatching {
                val raw = Files.readString(file, StandardCharsets.UTF_8)
                val parsed = PolyPlusClient.JSON.decodeFromString(FrostWaypointFile.serializer(), raw)
                items.addAll(parsed.waypoints)
                if (parsed.displayName.isNotBlank() && activeDisplayName.isBlank()) {
                    activeDisplayName = parsed.displayName
                }
            }.onFailure { err ->
                LOGGER.warn("Failed to load Frost waypoints from {}", file, err)
            }
        }
        revision++
    }

    @Synchronized
    private fun saveLocked() {
        val worldId = activeWorldId ?: return
        val file = storeFile(worldId)
        val payload = FrostWaypointFile(
            worldKey = worldId,
            displayName = activeDisplayName,
            waypoints = items.toList(),
        )
        runCatching {
            Files.createDirectories(file.parent)
            val tmp = file.resolveSibling("${file.fileName}.tmp")
            val text = PolyPlusClient.JSON.encodeToString(FrostWaypointFile.serializer(), payload)
            Files.writeString(tmp, text, StandardCharsets.UTF_8)
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { err ->
            LOGGER.warn("Failed to save Frost waypoints to {}", file, err)
        }
    }

    fun baseDirectory(): Path = baseDirOverride ?: runCatching {
        ConfigManager.active().folder.resolve(PolyPlusConstants.ID)
    }.getOrElse {
        Minecraft.getInstance().gameDirectory.toPath().resolve("oneconfig").resolve(PolyPlusConstants.ID)
    }

    private fun storeFile(worldId: String): Path =
        baseDirectory().resolve("waypoints").resolve("$worldId.json")
}
//?}
