package org.polyfrost.polyplus.client.map

import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import com.mojang.blaze3d.platform.InputConstants
import org.polyfrost.oneconfig.api.config.v1.Config
import org.polyfrost.oneconfig.api.config.v1.ConfigManager
import org.polyfrost.oneconfig.api.config.v1.Property
import org.polyfrost.oneconfig.api.config.v1.annotations.Dropdown
import org.polyfrost.oneconfig.api.config.v1.annotations.Keybind
import org.polyfrost.oneconfig.api.config.v1.annotations.Slider
import org.polyfrost.oneconfig.api.config.v1.annotations.Switch
import org.polyfrost.oneconfig.api.ui.v1.keybind.KeyModifiers
import org.polyfrost.oneconfig.api.ui.v1.keybind.OneConfigKeybind
import org.polyfrost.polyplus.PolyPlusConstants

object FrostMapConfig : Config(
    "${PolyPlusConstants.ID}-map.json",
    "Map & Waypoints",
    Category.OTHER,
) {
    val enabledState = mutableStateOf(false)
    val minimapEnabledState = mutableStateOf(true)
    val minimapShapeState = mutableIntStateOf(0)
    val minimapPositionState = mutableIntStateOf(0)
    val minimapSizeState = mutableFloatStateOf(116f)
    val minimapRoundnessState = mutableFloatStateOf(10f)
    val minimapRadiusState = mutableFloatStateOf(64f)
    val showCoordinatesState = mutableStateOf(true)
    val rotateMinimapState = mutableStateOf(false)
    val showCompassState = mutableStateOf(true)
    val showChunkGridState = mutableStateOf(false)
    val showWaypointsOnMinimapState = mutableStateOf(true)
    val showWorldBeamsState = mutableStateOf(true)
    val showWorldPinsState = mutableStateOf(true)
    val maxBeamDistanceState = mutableFloatStateOf(512f)
    val caveModeState = mutableIntStateOf(0)

    @JvmStatic
    @Switch(
        title = "Enable Map & Waypoints",
        description = "Enable the Frost Client side minimap, full world map, and per-world waypoints. Off by default for zero performance impact.",
    )
    var enabled = false

    @JvmStatic
    @Switch(
        title = "Show Side Minimap",
        description = "Show the minimap HUD on the side of your screen while playing.",
        subcategory = "Minimap",
    )
    var minimapEnabled = true

    @JvmStatic
    @Dropdown(
        title = "Minimap Shape",
        description = "Choose between a rounded square or circular minimap frame.",
        options = ["Square", "Circle"],
        subcategory = "Minimap",
    )
    var minimapShape = 0

    @JvmStatic
    @Dropdown(
        title = "Screen Location",
        description = "Choose where the minimap appears on your screen.",
        options = ["Top Right", "Top Left", "Bottom Right", "Bottom Left"],
        subcategory = "Minimap",
    )
    var minimapPosition = 0

    @JvmStatic
    @Slider(
        title = "Minimap Size",
        description = "Width and height of the minimap HUD in GUI pixels.",
        min = 72f,
        max = 220f,
        step = 4f,
        subcategory = "Minimap",
    )
    var minimapSize = 116f

    @JvmStatic
    @Slider(
        title = "Corner Roundness",
        description = "Roundness of the corners when Minimap Shape is set to Square.",
        min = 0f,
        max = 28f,
        step = 2f,
        subcategory = "Minimap",
    )
    var minimapRoundness = 10f

    @JvmStatic
    @Slider(
        title = "Minimap Radius (Blocks)",
        description = "How many blocks around you the minimap covers.",
        min = 24f,
        max = 192f,
        step = 8f,
        subcategory = "Minimap",
    )
    var minimapRadius = 64f

    @JvmStatic
    @Slider(
        title = "Minimap Opacity",
        description = "Transparency of the minimap terrain fill.",
        min = 0.45f,
        max = 1.0f,
        step = 0.05f,
        subcategory = "Minimap",
    )
    var minimapOpacity = 0.95f

    @JvmStatic
    @Dropdown(
        title = "Frame Style",
        description = "Visual border style used on the side minimap HUD.",
        options = ["Frost Cyan", "Minimal Glass", "Midnight"],
        subcategory = "Minimap",
    )
    var minimapBorderStyle = 0

    @JvmStatic
    @Switch(
        title = "Rotate Minimap With Player",
        description = "Rotate the minimap terrain to match where you are looking instead of keeping north up.",
        subcategory = "Minimap",
    )
    var rotateMinimap = false

    @JvmStatic
    @Switch(
        title = "Show Compass Markers",
        description = "Display N, E, S, W orientation markers cleanly around the minimap border.",
        subcategory = "Minimap",
    )
    var showCompass = true

    @JvmStatic
    @Switch(
        title = "Show Chunk Grid",
        description = "Draw subtle 16x16 chunk boundary lines across the minimap terrain.",
        subcategory = "Minimap",
    )
    var showChunkGrid = false

    @JvmStatic
    @Switch(
        title = "Show Coordinates Under Minimap",
        description = "Display your current X, Y, Z coordinates and dimension beneath the minimap.",
        subcategory = "Minimap",
    )
    var showCoordinates = true

    @JvmStatic
    @Switch(
        title = "Show Waypoints on Minimap",
        description = "Draw saved waypoints for the current world and dimension on the minimap.",
        subcategory = "Minimap",
    )
    var showWaypointsOnMinimap = true

    @JvmStatic
    @Dropdown(
        title = "Cave / Underground Mode",
        description = "Automatically switch to an underground slice when inside caves or under a roof.",
        options = ["Auto", "Always On", "Surface Only"],
        subcategory = "Underground & Caves",
    )
    var caveMode = 0

    @JvmStatic
    @Slider(
        title = "Cave Scan Range (Blocks)",
        description = "Vertical block range around your Y level scanned in underground cave mode.",
        min = 8f,
        max = 48f,
        step = 4f,
        subcategory = "Underground & Caves",
    )
    var caveScanDepth = 20f

    @JvmStatic
    @Switch(
        title = "Show 3D Waypoint Beams",
        description = "Draw vertical beacon beams in the world at saved waypoint locations.",
        subcategory = "Waypoints",
    )
    var showWorldBeams = true

    @JvmStatic
    @Switch(
        title = "Show Waypoint Distance Labels",
        description = "Draw waypoint pins, names, and distances in the world.",
        subcategory = "Waypoints",
    )
    var showWorldPins = true

    @JvmStatic
    @Slider(
        title = "Max Beam Distance",
        description = "Maximum distance in blocks for rendering 3D waypoint beams.",
        min = 64f,
        max = 2048f,
        step = 32f,
        subcategory = "Waypoints",
    )
    var maxBeamDistance = 512f

    @Keybind(
        title = "Open Map",
        subcategory = "Keybinds",
        description = "Open or close the Frost Client full map and waypoints screen.",
    )
    var openMapKeybind = OneConfigKeybind(
        intArrayOf(InputConstants.KEY_F, InputConstants.KEY_G),
        null,
        KeyModifiers.NONE,
        0L,
    ) { state ->
        //? if > 1.8.9 {
        if (state) FrostMapController.onOpenMapKeybind()
        //?}
        true
    }

    @Keybind(
        title = "Create Waypoint (Popup)",
        subcategory = "Keybinds",
        description = "Open a popup to enter a name and save a waypoint.",
    )
    var addWaypointKeybind = OneConfigKeybind(
        intArrayOf(InputConstants.KEY_F, InputConstants.KEY_H),
        null,
        KeyModifiers.NONE,
        0L,
    ) { state ->
        //? if > 1.8.9 {
        if (state) FrostMapController.onAddWaypointKeybind()
        //?}
        true
    }

    @Keybind(
        title = "Instant Waypoint",
        subcategory = "Keybinds",
        description = "Drop a waypoint immediately at your current location.",
    )
    var instantWaypointKeybind = OneConfigKeybind(
        intArrayOf(InputConstants.KEY_F, InputConstants.KEY_J),
        null,
        KeyModifiers.NONE,
        0L,
    ) { state ->
        //? if > 1.8.9 {
        if (state) FrostMapController.onInstantWaypointKeybind()
        //?}
        true
    }

    init {
        preload()
        syncAllStates()
        addCallback<Boolean>("enabled") { active ->
            enabledState.value = active
            //? if > 1.8.9 {
            if (!active) {
                FrostMapTiles.clear()
            }
            //?}
            false
        }
        addCallback<Boolean>("minimapEnabled") { v -> minimapEnabledState.value = v; false }
        addCallback<Int>("minimapShape") { v -> minimapShapeState.intValue = v.coerceIn(0, 1); false }
        addCallback<Int>("minimapPosition") { v ->
            val clamped = v.coerceIn(0, 3)
            minimapPositionState.intValue = clamped
            //? if > 1.8.9 {
            FrostMinimapHud.applyPositionPreset(clamped)
            //?}
            false
        }
        addCallback<Float>("minimapSize") { v -> minimapSizeState.floatValue = v.coerceIn(72f, 220f); false }
        addCallback<Float>("minimapRoundness") { v -> minimapRoundnessState.floatValue = v.coerceIn(0f, 28f); false }
        addCallback<Float>("minimapRadius") { v -> minimapRadiusState.floatValue = v.coerceIn(24f, 192f); false }
        addCallback<Boolean>("showCoordinates") { v -> showCoordinatesState.value = v; false }
        addCallback<Boolean>("rotateMinimap") { v -> rotateMinimapState.value = v; false }
        addCallback<Boolean>("showCompass") { v -> showCompassState.value = v; false }
        addCallback<Boolean>("showChunkGrid") { v -> showChunkGridState.value = v; false }
        addCallback<Boolean>("showWaypointsOnMinimap") { v -> showWaypointsOnMinimapState.value = v; false }
        addCallback<Boolean>("showWorldBeams") { v -> showWorldBeamsState.value = v; false }
        addCallback<Boolean>("showWorldPins") { v -> showWorldPinsState.value = v; false }
        addCallback<Float>("maxBeamDistance") { v -> maxBeamDistanceState.floatValue = v.coerceIn(64f, 2048f); false }
        addCallback<Int>("caveMode") { v -> caveModeState.intValue = v.coerceIn(0, 2); false }
    }

    fun updateEnabled(active: Boolean) {
        enabled = active
        enabledState.value = active
        persistProperty("enabled", active)
        //? if > 1.8.9 {
        if (!active) {
            FrostMapTiles.clear()
        }
        //?}
    }

    fun updateMinimapEnabled(active: Boolean) {
        minimapEnabled = active
        minimapEnabledState.value = active
        persistProperty("minimapEnabled", active)
    }

    fun updateMinimapShape(shape: Int) {
        val clamped = shape.coerceIn(0, 1)
        minimapShape = clamped
        minimapShapeState.intValue = clamped
        persistProperty("minimapShape", clamped)
    }

    fun updateMinimapPosition(preset: Int) {
        val clamped = preset.coerceIn(0, 3)
        minimapPosition = clamped
        minimapPositionState.intValue = clamped
        persistProperty("minimapPosition", clamped)
        //? if > 1.8.9 {
        FrostMinimapHud.applyPositionPreset(clamped)
        //?}
    }

    fun updateMinimapSize(size: Float) {
        val clamped = size.coerceIn(72f, 220f)
        minimapSize = clamped
        minimapSizeState.floatValue = clamped
        persistProperty("minimapSize", clamped)
        //? if > 1.8.9 {
        FrostMinimapHud.applyPositionPresetIfEdgePinned()
        //?}
    }

    fun updateMinimapRoundness(roundness: Float) {
        val clamped = roundness.coerceIn(0f, 28f)
        minimapRoundness = clamped
        minimapRoundnessState.floatValue = clamped
        persistProperty("minimapRoundness", clamped)
    }

    fun updateMinimapRadius(radius: Float) {
        val clamped = radius.coerceIn(24f, 192f)
        minimapRadius = clamped
        minimapRadiusState.floatValue = clamped
        persistProperty("minimapRadius", clamped)
    }

    fun updateShowCoordinates(show: Boolean) {
        showCoordinates = show
        showCoordinatesState.value = show
        persistProperty("showCoordinates", show)
    }

    fun updateRotateMinimap(rotate: Boolean) {
        rotateMinimap = rotate
        rotateMinimapState.value = rotate
        persistProperty("rotateMinimap", rotate)
    }

    fun updateShowCompass(show: Boolean) {
        showCompass = show
        showCompassState.value = show
        persistProperty("showCompass", show)
    }

    fun updateShowChunkGrid(show: Boolean) {
        showChunkGrid = show
        showChunkGridState.value = show
        persistProperty("showChunkGrid", show)
    }

    fun updateShowWaypointsOnMinimap(show: Boolean) {
        showWaypointsOnMinimap = show
        showWaypointsOnMinimapState.value = show
        persistProperty("showWaypointsOnMinimap", show)
    }

    fun updateShowWorldBeams(show: Boolean) {
        showWorldBeams = show
        showWorldBeamsState.value = show
        persistProperty("showWorldBeams", show)
    }

    fun updateShowWorldPins(show: Boolean) {
        showWorldPins = show
        showWorldPinsState.value = show
        persistProperty("showWorldPins", show)
    }

    fun updateMaxBeamDistance(distance: Float) {
        val clamped = distance.coerceIn(64f, 2048f)
        maxBeamDistance = clamped
        maxBeamDistanceState.floatValue = clamped
        persistProperty("maxBeamDistance", clamped)
    }

    fun updateCaveMode(mode: Int) {
        val clamped = mode.coerceIn(0, 2)
        caveMode = clamped
        caveModeState.intValue = clamped
        persistProperty("caveMode", clamped)
    }

    private fun syncAllStates() {
        enabledState.value = enabled
        minimapEnabledState.value = minimapEnabled
        minimapShapeState.intValue = minimapShape.coerceIn(0, 1)
        minimapPositionState.intValue = minimapPosition.coerceIn(0, 3)
        minimapSizeState.floatValue = minimapSize.coerceIn(72f, 220f)
        minimapRoundnessState.floatValue = minimapRoundness.coerceIn(0f, 28f)
        minimapRadiusState.floatValue = minimapRadius.coerceIn(24f, 192f)
        showCoordinatesState.value = showCoordinates
        rotateMinimapState.value = rotateMinimap
        showCompassState.value = showCompass
        showChunkGridState.value = showChunkGrid
        showWaypointsOnMinimapState.value = showWaypointsOnMinimap
        showWorldBeamsState.value = showWorldBeams
        showWorldPinsState.value = showWorldPins
        maxBeamDistanceState.floatValue = maxBeamDistance.coerceIn(64f, 2048f)
        caveModeState.intValue = caveMode.coerceIn(0, 2)
    }

    private fun <T> persistProperty(propId: String, value: T) {
        runCatching {
            val tree = ConfigManager.active().trees().firstOrNull { it.id == "${PolyPlusConstants.ID}-map.json" }
            if (tree != null) {
                val prop = tree.getProp(propId)
                if (prop != null) {
                    @Suppress("UNCHECKED_CAST")
                    (prop as Property<T>).set(value)
                }
                ConfigManager.active().save(tree)
            } else {
                save()
            }
        }.onFailure {
            save()
        }
    }
}
