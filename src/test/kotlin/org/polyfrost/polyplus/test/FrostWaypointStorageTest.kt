package org.polyfrost.polyplus.test

//? if > 1.8.9 {
import com.mojang.blaze3d.platform.InputConstants
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.polyfrost.polyplus.client.FrostBranding
import org.polyfrost.polyplus.client.map.FrostMapConfig
import org.polyfrost.polyplus.client.map.FrostMapProjection
import org.polyfrost.polyplus.client.map.FrostWaypointIcons
import org.polyfrost.polyplus.client.map.FrostWaypointStore
import org.polyfrost.polyplus.client.map.FrostWorldKey
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class FrostWaypointStorageTest {
    @AfterEach
    fun tearDown() {
        FrostWaypointStore.worldOverride = null
        FrostWaypointStore.baseDirOverride = null
        FrostWaypointStore.syncWorld(null)
    }

    @Test
    fun `waypoints are isolated per world and per dimension`(@TempDir tempDir: Path) {
        FrostWaypointStore.baseDirOverride = tempDir
        val worldAOverworld = FrostWorldKey("sp_world_a_111111", "World A", "minecraft:overworld")
        val worldANether = FrostWorldKey("sp_world_a_111111", "World A", "minecraft:the_nether")
        val worldBOverworld = FrostWorldKey("sp_world_b_222222", "World B", "minecraft:overworld")
        val serverOverworld = FrostWorldKey("mp_play_example_333333", "Play Server", "minecraft:overworld")

        FrostWaypointStore.worldOverride = worldAOverworld
        val baseWp = FrostWaypointStore.add("Home Base", 100, 64, -200, colorRgb = 0x38BDF8)
        assertNotNull(baseWp)
        assertEquals(1, FrostWaypointStore.inCurrentDimension().size)

        FrostWaypointStore.worldOverride = worldANether
        assertTrue(FrostWaypointStore.inCurrentDimension().isEmpty())
        FrostWaypointStore.add("Blaze Farm", 12, 70, 34, colorRgb = 0xEF4444)
        assertEquals(1, FrostWaypointStore.inCurrentDimension().size)
        assertEquals(2, FrostWaypointStore.allInCurrentWorld().size)

        FrostWaypointStore.worldOverride = worldBOverworld
        assertTrue(FrostWaypointStore.allInCurrentWorld().isEmpty())
        FrostWaypointStore.add("Village", -450, 68, 90, colorRgb = 0x22C55E)
        assertEquals(1, FrostWaypointStore.inCurrentDimension().size)

        FrostWaypointStore.worldOverride = serverOverworld
        assertTrue(FrostWaypointStore.allInCurrentWorld().isEmpty())

        // Reload World A from disk to confirm persistence without cross-world merge
        FrostWaypointStore.syncWorld(null)
        FrostWaypointStore.worldOverride = worldAOverworld
        val reloadedA = FrostWaypointStore.inCurrentDimension()
        assertEquals(1, reloadedA.size)
        assertEquals("Home Base", reloadedA.single().name)
    }

    @Test
    fun `map feature defaults to disabled with expected F-chord keybinds`() {
        assertFalse(FrostMapConfig.enabled)
        assertEquals(0, FrostMapConfig.caveMode)
        assertEquals(0, FrostMapConfig.minimapShape)
        assertEquals(0, FrostMapConfig.minimapPosition)
        assertTrue(FrostMapConfig.showCompass)
        assertTrue(FrostMapConfig.showCoordinates)
        assertTrue(FrostMapConfig.showWorldBeams)
        assertArrayEquals(intArrayOf(InputConstants.KEY_F, InputConstants.KEY_G), FrostMapConfig.openMapKeybind.keyCodes)
        assertArrayEquals(intArrayOf(InputConstants.KEY_F, InputConstants.KEY_H), FrostMapConfig.addWaypointKeybind.keyCodes)
        assertArrayEquals(intArrayOf(InputConstants.KEY_F, InputConstants.KEY_J), FrostMapConfig.instantWaypointKeybind.keyCodes)
    }

    @Test
    fun `keybind categories remove One prefix on Config entries and show FrostConfig on Map and Waypoints`() {
        assertEquals("FrostConfig (Config)", FrostBranding.rebrandKeybindCategory("FrostConfig (OneConfig)"))
        assertEquals("FrostConfig (Config)", FrostBranding.rebrandKeybindCategory("OneConfig (OneConfig)"))
        assertEquals("Frost Launcher (Config)", FrostBranding.rebrandKeybindCategory("Frost Launcher (OneConfig)"))
        assertEquals("Map & Waypoints (FrostConfig)", FrostBranding.rebrandKeybindCategory("Map & Waypoints (OneConfig)"))
        assertEquals("FrostConfig", FrostBranding.rebrandKeybindCategory("OneConfig"))
        assertEquals("Movement", FrostBranding.rebrandKeybindCategory("Movement"))
    }

    @Test
    fun `waypoint icons persist cleanly and fall back to default pin`(@TempDir tempDir: Path) {
        FrostWaypointStore.baseDirOverride = tempDir
        val world = FrostWorldKey("sp_icon_test_999999", "Icon Test", "minecraft:overworld")
        FrostWaypointStore.worldOverride = world

        val savedHome = FrostWaypointStore.add("My Base", 10, 70, 20, colorRgb = 0x22C55E, icon = "home")
        val savedFallback = FrostWaypointStore.add("Unknown", 30, 70, 40, colorRgb = 0xEF4444, icon = "nonexistent")
        assertNotNull(savedHome)
        assertNotNull(savedFallback)
        assertEquals("home", savedHome?.icon)
        assertEquals(FrostWaypointIcons.DEFAULT_ID, savedFallback?.icon)

        FrostWaypointStore.update(savedHome!!.copy(icon = "star"))
        FrostWaypointStore.syncWorld(null)
        FrostWaypointStore.worldOverride = world
        val reloaded = FrostWaypointStore.inCurrentDimension()
        assertEquals("star", reloaded.first { it.name == "My Base" }.icon)
        assertEquals(FrostWaypointIcons.DEFAULT_ID, reloaded.first { it.name == "Unknown" }.icon)
        assertEquals(10, FrostWaypointIcons.PRESETS.size)
    }

    @Test
    fun `rotated minimap projection places ahead targets up, right targets right, and inverts terrain transform cleanly`() {
        val yaws = listOf(0f, 45f, 90f, 135f, 180f, -180f, -135f, -90f, -45f)
        for (yaw in yaws) {
            val forward = FrostMapProjection.playerForwardWorld(yaw)
            val right = FrostMapProjection.playerRightWorld(yaw)

            // 1. Rotated terrain top-of-minimap (screenDy = -10) must sample ahead (+forward); bottom (+10) behind (-forward)
            val topTerrain = FrostMapProjection.rotatedScreenDeltaToWorldDelta(0.0, -10.0, yaw)
            assertEquals(forward.x * 10.0, topTerrain.x, 1e-6, "top terrain X mismatch at yaw=$yaw")
            assertEquals(forward.y * 10.0, topTerrain.y, 1e-6, "top terrain Z mismatch at yaw=$yaw")

            val rightTerrain = FrostMapProjection.rotatedScreenDeltaToWorldDelta(10.0, 0.0, yaw)
            assertEquals(right.x * 10.0, rightTerrain.x, 1e-6, "right terrain X mismatch at yaw=$yaw")
            assertEquals(right.y * 10.0, rightTerrain.y, 1e-6, "right terrain Z mismatch at yaw=$yaw")

            // 2. Waypoint directly in front of player (25 blocks along forward) must render UP (screenY < 0, screenX = 0)
            val aheadWp = FrostMapProjection.worldDeltaToMinimapDelta(
                worldDx = forward.x * 25.0,
                worldDz = forward.y * 25.0,
                yawDeg = yaw,
                rotateWithPlayer = true,
            )
            assertEquals(0.0, aheadWp.x, 1e-6, "ahead waypoint drifted horizontally at yaw=$yaw")
            assertEquals(-25.0, aheadWp.y, 1e-6, "ahead waypoint should be UP (-25) at yaw=$yaw")

            // 3. Walking forward 5 blocks toward that village shrinks distance from 25 -> 20 cleanly
            val closerWp = FrostMapProjection.worldDeltaToMinimapDelta(
                worldDx = forward.x * 20.0,
                worldDz = forward.y * 20.0,
                yawDeg = yaw,
                rotateWithPlayer = true,
            )
            assertTrue(abs(closerWp.y) < abs(aheadWp.y), "walking forward must move ahead target closer to center at yaw=$yaw")

            // 4. Waypoint behind player (-25 * forward) must render DOWN (screenY = +25)
            val behindWp = FrostMapProjection.worldDeltaToMinimapDelta(
                worldDx = -forward.x * 25.0,
                worldDz = -forward.y * 25.0,
                yawDeg = yaw,
                rotateWithPlayer = true,
            )
            assertEquals(25.0, behindWp.y, 1e-6, "behind waypoint should be DOWN (+25) at yaw=$yaw")

            // 5. Turning right (+30 deg clockwise) must move a previously ahead marker to the LEFT (screenX < 0)
            val turnedRightWp = FrostMapProjection.worldDeltaToMinimapDelta(
                worldDx = forward.x * 25.0,
                worldDz = forward.y * 25.0,
                yawDeg = yaw + 30f,
                rotateWithPlayer = true,
            )
            assertTrue(turnedRightWp.x < -10.0, "turning head right must move target LEFT on rotated minimap at yaw=$yaw")

            // 6. Inverse consistency between terrain sampling and marker projection
            val sampleWorld = FrostMapProjection.rotatedScreenDeltaToWorldDelta(13.0, -7.0, yaw)
            val roundTrip = FrostMapProjection.worldDeltaToMinimapDelta(sampleWorld.x, sampleWorld.y, yaw, rotateWithPlayer = true)
            assertEquals(13.0, roundTrip.x, 1e-6)
            assertEquals(-7.0, roundTrip.y, 1e-6)

            // 7. Compass North badge direction matches projected world North (0, -1)
            val northAngle = FrostMapProjection.compassNorthAngleRad(yaw, rotateWithPlayer = true)
            val projectedNorth = FrostMapProjection.worldDeltaToMinimapDelta(0.0, -1.0, yaw, rotateWithPlayer = true)
            assertEquals(projectedNorth.x, cos(northAngle), 1e-6, "compass North cos mismatch at yaw=$yaw")
            assertEquals(projectedNorth.y, sin(northAngle), 1e-6, "compass North sin mismatch at yaw=$yaw")
        }

        // North-up arrow direction checks: North (-PI/2 Up), East (0 Right), South (+PI/2 Down), West (PI Left)
        val arrowNorth = FrostMapProjection.playerArrowAngleRad(180f, rotateWithPlayer = false)
        assertEquals(0.0, cos(arrowNorth), 1e-6)
        assertEquals(-1.0, sin(arrowNorth), 1e-6)
        val arrowEast = FrostMapProjection.playerArrowAngleRad(-90f, rotateWithPlayer = false)
        assertEquals(1.0, cos(arrowEast), 1e-6)
        assertEquals(0.0, sin(arrowEast), 1e-6)
        val arrowSouth = FrostMapProjection.playerArrowAngleRad(0f, rotateWithPlayer = false)
        assertEquals(0.0, cos(arrowSouth), 1e-6)
        assertEquals(1.0, sin(arrowSouth), 1e-6)
        val arrowWest = FrostMapProjection.playerArrowAngleRad(90f, rotateWithPlayer = false)
        assertEquals(-1.0, cos(arrowWest), 1e-6)
        assertEquals(0.0, sin(arrowWest), 1e-6)
    }
}
//?}
