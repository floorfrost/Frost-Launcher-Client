@file:OptIn(ExperimentalOneConfigUiApi::class, ExperimentalDesignUiApi::class)

package org.polyfrost.polyplus.client.gui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import net.minecraft.client.Minecraft
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.components.ControlSize
import org.polyfrost.design.ui.components.ControlStyle
import org.polyfrost.design.ui.components.ScrollContainer
import org.polyfrost.design.ui.components.Switch
import org.polyfrost.design.ui.components.Text
import org.polyfrost.design.ui.components.TextButton
import org.polyfrost.design.ui.theme.PolyTheme
import org.polyfrost.oneconfig.api.hud.v1.HudManager
import org.polyfrost.oneconfig.api.ui.v1.ExperimentalOneConfigUiApi
import org.polyfrost.oneconfig.api.ui.v1.ModsPageDecorator
import org.polyfrost.oneconfig.api.ui.v1.ModsPageDecorators
import org.polyfrost.oneconfig.api.ui.v1.OneConfigUI
import org.polyfrost.oneconfig.api.ui.v1.page.OneConfigDestination
import org.polyfrost.oneconfig.api.ui.v1.page.OneConfigPage
import org.polyfrost.oneconfig.api.ui.v1.page.OneConfigPages
import org.polyfrost.oneconfig.api.ui.v1.page.PageGroup
import org.polyfrost.oneconfig.api.ui.v1.page.PageText
import org.polyfrost.oneconfig.api.ui.v1.page.currentPageSearchQueryOrNull
import org.polyfrost.polyplus.PolyPlusConstants
import org.polyfrost.polyplus.client.map.FrostMapConfig
import org.polyfrost.polyplus.client.utils.ClientPlatform
import kotlin.math.abs
import kotlin.math.roundToInt
//? if > 1.8.9 {
import org.polyfrost.polyplus.client.map.FrostMapController
import org.polyfrost.polyplus.client.map.FrostMapTiles
//?}

object FrostModsIntegration {
    private const val INSTALLED_MODS_PAGE = "oneconfig:mods"
    private const val FROST_MODS_PAGE = "polyplus:frostmods"
    private const val KEYBINDS_PAGE = "oneconfig:keybinds"
    private const val MODS_GROUP_ORDER = 150

    private val frostModsPage = object : OneConfigPage(
        FROST_MODS_PAGE,
        PageText.literal("Frost Mods"),
        "assets/polyplus/mainmenu/logo.svg",
        PageGroup.MODS_AND_OPTIONS,
    ) {
        override val order: Int get() = MODS_GROUP_ORDER

        @Composable
        override fun Content() = FrostModsPageContent()
    }

    private val installedModsDecorator = object : ModsPageDecorator() {
        @Composable
        override fun Decorate(content: @Composable () -> Unit) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ModsSwitcherBar(frostSelected = false)
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    content()
                }
            }
        }
    }

    private var registered = false

    fun register() {
        if (registered) return
        registered = true
        OneConfigPages.registerIfAbsent(frostModsPage)
        ModsPageDecorators.register(installedModsDecorator)
    }

    @Composable
    private fun ModsSwitcherBar(frostSelected: Boolean) {
        val theme = PolyTheme.current
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(PolyTheme.shape(10.dp))
                .background(theme.componentBackground)
                .border(1.dp, theme.borderColor, PolyTheme.shape(10.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(
                "Installed Mods",
                {
                    if (frostSelected) {
                        OneConfigUI.open(INSTALLED_MODS_PAGE)
                    }
                },
                style = if (!frostSelected) ControlStyle.Primary else ControlStyle.Secondary,
                size = ControlSize.Regular,
            )
            TextButton(
                "Frost Client Mods",
                {
                    if (!frostSelected) {
                        OneConfigUI.open(frostModsPage)
                    }
                },
                style = if (frostSelected) ControlStyle.Primary else ControlStyle.Secondary,
                size = ControlSize.Regular,
            )
            Spacer(Modifier.weight(1f))
            Text(
                if (frostSelected) "Built-in Frost Client modules" else "Downloaded & external mods",
                color = theme.textColorSecondary,
                style = theme.typography.small,
            )
        }
    }

    private data class BuiltinModuleSpec(
        val id: String,
        val title: String,
        val description: String,
        val badge: String,
        val onOpen: () -> Unit,
    )

    @Composable
    private fun FrostModsPageContent() {
        val theme = PolyTheme.current
        val query = currentPageSearchQueryOrNull.orEmpty().trim()
        var editingMapConfig by remember { mutableStateOf(false) }

        if (editingMapConfig) {
            FrostMapConfigPanel(onBack = { editingMapConfig = false })
            return
        }

        val modules = remember {
            listOf(
                BuiltinModuleSpec(
                    id = "general",
                    title = "Frost Client Core",
                    description = "Startup screen, performance telemetry, partner servers, window title, and watermark.",
                    badge = "Built-in",
                    onOpen = { openModConfig("${PolyPlusConstants.ID}.json") },
                ),
                BuiltinModuleSpec(
                    id = "wardrobe",
                    title = "Wardrobe & Capes",
                    description = "Customize Frost Client skins, animated capes, outfits, and cosmetics sync.",
                    badge = "Built-in",
                    onOpen = { OneConfigUI.open("polyplus:wardrobe") },
                ),
                BuiltinModuleSpec(
                    id = "lobby",
                    title = "Lobby & Friends",
                    description = "3D Frost lobby scene, friends presence, and lobby ambience controls.",
                    badge = "Built-in",
                    onOpen = { openModConfig("${PolyPlusConstants.ID}-lobby.json") },
                ),
                BuiltinModuleSpec(
                    id = "mainmenu",
                    title = "Main Menu",
                    description = "Frost Classic main menu layout and quick-launch widgets.",
                    badge = "Built-in",
                    onOpen = { openModConfig("${PolyPlusConstants.ID}-mainmenu.json") },
                ),
                BuiltinModuleSpec(
                    id = "pause",
                    title = "Pause Screen",
                    description = "Custom pause menu styles, media hold, and pause screen widgets.",
                    badge = "Built-in",
                    onOpen = { openModConfig("${PolyPlusConstants.ID}-pause.json") },
                ),
                BuiltinModuleSpec(
                    id = "screens",
                    title = "Custom Screens",
                    description = "Frost-styled world creation, connecting, and options screens.",
                    badge = "Built-in",
                    onOpen = { openModConfig("${PolyPlusConstants.ID}-screens.json") },
                ),
            )
        }
        val showMap = query.isEmpty() ||
            "map".contains(query, ignoreCase = true) ||
            "waypoint".contains(query, ignoreCase = true) ||
            "minimap".contains(query, ignoreCase = true)
        val filteredModules = if (query.isEmpty()) {
            modules
        } else {
            modules.filter {
                it.title.contains(query, ignoreCase = true) ||
                    it.description.contains(query, ignoreCase = true)
            }
        }

        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ModsSwitcherBar(frostSelected = true)
            ScrollContainer(rememberScrollState(), Modifier.fillMaxWidth().weight(1f), scrollbar = false) {
                Column(
                    Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (showMap) {
                        MapAndWaypointsCard(onOpenConfig = { editingMapConfig = true })
                    }
                    filteredModules.forEach { module ->
                        BuiltinModuleCard(module)
                    }
                    if (!showMap && filteredModules.isEmpty()) {
                        Text(
                            "No built-in Frost Client mods match \"$query\".",
                            color = theme.textColorSecondary,
                            style = theme.typography.body,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun MapAndWaypointsCard(onOpenConfig: () -> Unit) {
        val theme = PolyTheme.current
        val accent = PolyTheme.accent
        val enabled = FrostMapConfig.enabledState.value
        val inWorld = ClientPlatform.inWorld() && Minecraft.getInstance().player != null
        //? if > 1.8.9 {
        val cachedChunks = if (enabled) FrostMapTiles.exploredChunkCount(FrostMapTiles.isCaveActive()) else 0
        //?} else {
        /*val cachedChunks = 0
        *///?}
        val statusText = if (enabled) {
            if (cachedChunks > 0) "Enabled • $cachedChunks chunks cached" else "Enabled • Ready"
        } else {
            "Disabled by default • 0 FPS overhead"
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(PolyTheme.shape(12.dp))
                .background(theme.componentBackground)
                .border(
                    1.dp,
                    if (enabled) accent else theme.borderColor,
                    PolyTheme.shape(12.dp),
                )
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "Map & Waypoints",
                            style = theme.typography.body.copy(fontWeight = FontWeight.SemiBold),
                        )
                        Box(
                            modifier = Modifier
                                .clip(PolyTheme.shape(6.dp))
                                .background(
                                    if (enabled) accent.copy(alpha = 0.18f) else theme.borderColor.copy(alpha = 0.35f),
                                )
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        ) {
                            Text(
                                statusText,
                                color = if (enabled) accent else theme.textColorSecondary,
                                style = theme.typography.small,
                            )
                        }
                    }
                    Text(
                        "Side minimap HUD, interactive world map (F + G), waypoint naming popup (F + H), instant waypoint (F + J), and isolated per-world storage.",
                        color = theme.textColorSecondary,
                        style = theme.typography.small,
                    )
                }
                if (enabled) {
                    TextButton(
                        "Config",
                        onOpenConfig,
                        style = ControlStyle.Primary,
                        size = ControlSize.Regular,
                    )
                }
                Switch(enabled, { next -> FrostMapConfig.updateEnabled(next) })
            }

            if (enabled) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        "Keybinds",
                        { OneConfigUI.open(KEYBINDS_PAGE) },
                        style = ControlStyle.Secondary,
                        size = ControlSize.Regular,
                    )
                    TextButton(
                        "HUD Editor",
                        { HudManager.openEditor() },
                        style = ControlStyle.Secondary,
                        size = ControlSize.Regular,
                    )
                    Spacer(Modifier.weight(1f))
                    //? if > 1.8.9 {
                    TextButton(
                        "Open Map",
                        { FrostMapController.openFullMapFromUi() },
                        enabled = inWorld,
                        style = ControlStyle.Primary,
                        size = ControlSize.Regular,
                    )
                    //?}
                }
            }
        }
    }

    @Composable
    private fun FrostMapConfigPanel(onBack: () -> Unit) {
        val theme = PolyTheme.current
        val enabled = FrostMapConfig.enabledState.value
        val minimapEnabled = FrostMapConfig.minimapEnabledState.value
        val shapeValue = FrostMapConfig.minimapShapeState.intValue
        val posValue = FrostMapConfig.minimapPositionState.intValue
        val sizeValue = FrostMapConfig.minimapSizeState.floatValue
        val roundnessValue = FrostMapConfig.minimapRoundnessState.floatValue
        val radiusValue = FrostMapConfig.minimapRadiusState.floatValue
        val showCoords = FrostMapConfig.showCoordinatesState.value
        val showWaypoints = FrostMapConfig.showWaypointsOnMinimapState.value
        val rotateMap = FrostMapConfig.rotateMinimapState.value
        val showCompass = FrostMapConfig.showCompassState.value
        val showGrid = FrostMapConfig.showChunkGridState.value
        val showBeams = FrostMapConfig.showWorldBeamsState.value
        val showPins = FrostMapConfig.showWorldPinsState.value
        val beamDist = FrostMapConfig.maxBeamDistanceState.floatValue
        val caveValue = FrostMapConfig.caveModeState.intValue
        val inWorld = ClientPlatform.inWorld() && Minecraft.getInstance().player != null

        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ModsSwitcherBar(frostSelected = true)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PolyTheme.shape(10.dp))
                    .background(theme.componentBackground)
                    .border(1.dp, theme.borderColor, PolyTheme.shape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TextButton(
                    "← Back",
                    onBack,
                    style = ControlStyle.Secondary,
                    size = ControlSize.Regular,
                )
                Text(
                    "Map & Waypoints — Config",
                    style = theme.typography.body.copy(fontWeight = FontWeight.SemiBold),
                )
                Spacer(Modifier.weight(1f))
                TextButton(
                    "All Settings",
                    { openModConfig("${PolyPlusConstants.ID}-map.json") },
                    style = ControlStyle.Secondary,
                    size = ControlSize.Regular,
                )
                //? if > 1.8.9 {
                TextButton(
                    "Open Map",
                    { FrostMapController.openFullMapFromUi() },
                    enabled = inWorld,
                    style = ControlStyle.Primary,
                    size = ControlSize.Regular,
                )
                //?}
            }

            ScrollContainer(rememberScrollState(), Modifier.fillMaxWidth().weight(1f), scrollbar = false) {
                Column(
                    Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ConfigSectionCard("Waypoints & 3D Beams") {
                        ConfigToggleRow(
                            "Enable Map & Waypoints",
                            "Turn off anytime for zero CPU/GPU map overhead.",
                            enabled,
                        ) { FrostMapConfig.updateEnabled(it) }
                        ConfigToggleRow(
                            "Show 3D Waypoint Beams",
                            "Render vertical beacon light beams at your saved waypoints.",
                            showBeams,
                        ) { FrostMapConfig.updateShowWorldBeams(it) }
                        ConfigToggleRow(
                            "Show Waypoint Distance Labels",
                            "Show waypoint markers, names, and distance pins in the world.",
                            showPins,
                        ) { FrostMapConfig.updateShowWorldPins(it) }
                        ConfigStepperRow(
                            "Max Beam Distance",
                            "${beamDist.roundToInt()} blocks",
                            onDecrease = { FrostMapConfig.updateMaxBeamDistance(beamDist - 64f) },
                            onIncrease = { FrostMapConfig.updateMaxBeamDistance(beamDist + 64f) },
                        )
                    }

                    ConfigSectionCard("Minimap Shape, Size & Screen Location") {
                        ConfigToggleRow(
                            "Show Side Minimap",
                            "Display the live minimap HUD while playing.",
                            minimapEnabled,
                        ) { FrostMapConfig.updateMinimapEnabled(it) }

                        ConfigOptionRow("Minimap Shape", "Switch between a rounded square or circular frame.") {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                TextButton(
                                    "Square",
                                    { FrostMapConfig.updateMinimapShape(0) },
                                    style = if (shapeValue == 0) ControlStyle.Primary else ControlStyle.Secondary,
                                    size = ControlSize.Compact,
                                )
                                TextButton(
                                    "Circle",
                                    { FrostMapConfig.updateMinimapShape(1) },
                                    style = if (shapeValue == 1) ControlStyle.Primary else ControlStyle.Secondary,
                                    size = ControlSize.Compact,
                                )
                            }
                        }

                        ConfigOptionRow("Screen Location", "Choose which corner of your screen shows the minimap.") {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                val presets = listOf("Top Right", "Top Left", "Bottom Right", "Bottom Left")
                                presets.forEachIndexed { idx, label ->
                                    TextButton(
                                        label,
                                        { FrostMapConfig.updateMinimapPosition(idx) },
                                        style = if (posValue == idx) ControlStyle.Primary else ControlStyle.Secondary,
                                        size = ControlSize.Compact,
                                    )
                                }
                                TextButton(
                                    "Free Drag",
                                    { HudManager.openEditor() },
                                    style = ControlStyle.Secondary,
                                    size = ControlSize.Compact,
                                )
                            }
                        }

                        ConfigOptionRow("Minimap Size", "Resize the minimap smaller or larger (${sizeValue.roundToInt()}px).") {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                TextButton("-", { FrostMapConfig.updateMinimapSize(sizeValue - 8f) }, style = ControlStyle.Secondary, size = ControlSize.Compact)
                                listOf("Small" to 88f, "Medium" to 116f, "Large" to 152f, "XL" to 188f).forEach { (label, px) ->
                                    TextButton(
                                        label,
                                        { FrostMapConfig.updateMinimapSize(px) },
                                        style = if (abs(sizeValue - px) <= 4f) ControlStyle.Primary else ControlStyle.Secondary,
                                        size = ControlSize.Compact,
                                    )
                                }
                                TextButton("+", { FrostMapConfig.updateMinimapSize(sizeValue + 8f) }, style = ControlStyle.Secondary, size = ControlSize.Compact)
                            }
                        }

                        if (shapeValue == 0) {
                            ConfigStepperRow(
                                "Corner Roundness",
                                "${roundnessValue.roundToInt()}px",
                                onDecrease = { FrostMapConfig.updateMinimapRoundness(roundnessValue - 2f) },
                                onIncrease = { FrostMapConfig.updateMinimapRoundness(roundnessValue + 2f) },
                            )
                        }

                        ConfigStepperRow(
                            "Minimap Zoom Radius",
                            "${radiusValue.roundToInt()} blocks",
                            onDecrease = { FrostMapConfig.updateMinimapRadius(radiusValue - 8f) },
                            onIncrease = { FrostMapConfig.updateMinimapRadius(radiusValue + 8f) },
                        )

                        ConfigToggleRow(
                            "Show Coordinates Below Map",
                            "Show X, Y, Z coordinates and Cave/Dimension indicator below the minimap.",
                            showCoords,
                        ) { FrostMapConfig.updateShowCoordinates(it) }
                        ConfigToggleRow(
                            "Show Waypoints on Minimap",
                            "Draw saved waypoint pins inside and around the minimap border.",
                            showWaypoints,
                        ) { FrostMapConfig.updateShowWaypointsOnMinimap(it) }
                        ConfigToggleRow(
                            "Rotate Minimap With Player",
                            "Rotate terrain with camera facing instead of keeping North fixed up.",
                            rotateMap,
                        ) { FrostMapConfig.updateRotateMinimap(it) }
                        ConfigToggleRow(
                            "Show Compass Markers (N/E/S/W)",
                            "Show orientation markers around the minimap edge.",
                            showCompass,
                        ) { FrostMapConfig.updateShowCompass(it) }
                        ConfigToggleRow(
                            "Show Chunk Grid",
                            "Draw subtle 16x16 chunk boundary lines across the minimap.",
                            showGrid,
                        ) { FrostMapConfig.updateShowChunkGrid(it) }
                    }

                    ConfigSectionCard("Underground & Caves") {
                        ConfigOptionRow("Cave Mapping Mode", "Automatically slice underground tunnels around your Y level.") {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("Auto", "Always On", "Surface Only").forEachIndexed { idx, label ->
                                    TextButton(
                                        label,
                                        { FrostMapConfig.updateCaveMode(idx) },
                                        style = if (caveValue == idx) ControlStyle.Primary else ControlStyle.Secondary,
                                        size = ControlSize.Compact,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun ConfigSectionCard(
        title: String,
        content: @Composable () -> Unit,
    ) {
        val theme = PolyTheme.current
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(PolyTheme.shape(12.dp))
                .background(theme.componentBackground)
                .border(1.dp, theme.borderColor, PolyTheme.shape(12.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                title,
                style = theme.typography.body.copy(fontWeight = FontWeight.SemiBold),
            )
            content()
        }
    }

    @Composable
    private fun ConfigToggleRow(
        title: String,
        description: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit,
    ) {
        val theme = PolyTheme.current
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = theme.typography.body)
                Text(description, color = theme.textColorSecondary, style = theme.typography.small)
            }
            Switch(checked, onToggle)
        }
    }

    @Composable
    private fun ConfigOptionRow(
        title: String,
        description: String,
        control: @Composable () -> Unit,
    ) {
        val theme = PolyTheme.current
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = theme.typography.body)
                Text(description, color = theme.textColorSecondary, style = theme.typography.small)
            }
            control()
        }
    }

    @Composable
    private fun ConfigStepperRow(
        title: String,
        valueText: String,
        onDecrease: () -> Unit,
        onIncrease: () -> Unit,
    ) {
        val theme = PolyTheme.current
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, modifier = Modifier.weight(1f), style = theme.typography.body)
            TextButton("-", onDecrease, style = ControlStyle.Secondary, size = ControlSize.Compact)
            Text(valueText, color = theme.textColorSecondary, style = theme.typography.small)
            TextButton("+", onIncrease, style = ControlStyle.Secondary, size = ControlSize.Compact)
        }
    }

    @Composable
    private fun BuiltinModuleCard(module: BuiltinModuleSpec) {
        val theme = PolyTheme.current
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(PolyTheme.shape(12.dp))
                .background(theme.componentBackground)
                .border(1.dp, theme.borderColor, PolyTheme.shape(12.dp))
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        module.title,
                        style = theme.typography.body.copy(fontWeight = FontWeight.SemiBold),
                    )
                    Box(
                        modifier = Modifier
                            .clip(PolyTheme.shape(6.dp))
                            .background(theme.borderColor.copy(alpha = 0.35f))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            module.badge,
                            color = theme.textColorSecondary,
                            style = theme.typography.small,
                        )
                    }
                }
                Text(
                    module.description,
                    color = theme.textColorSecondary,
                    style = theme.typography.small,
                )
            }
            TextButton(
                "Configure",
                module.onOpen,
                style = ControlStyle.Secondary,
                size = ControlSize.Regular,
            )
        }
    }

    private fun openModConfig(id: String) {
        OneConfigUI.open(OneConfigDestination.ModConfig(OneConfigPages.modConfig(id)))
    }
}
