//? if > 1.8.9 {
@file:OptIn(ExperimentalOneConfigUiApi::class, ExperimentalDesignUiApi::class)

package org.polyfrost.polyplus.client.map

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as ComposeSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import org.polyfrost.compose.backend.asComposeImageBitmap
import org.polyfrost.compose.render.PolyBitmap
import org.polyfrost.design.ui.ExperimentalDesignUiApi
import org.polyfrost.design.ui.components.ControlSize
import org.polyfrost.design.ui.components.ControlStyle
import org.polyfrost.design.ui.components.DialogTitle
import org.polyfrost.design.ui.components.ModalDialog
import org.polyfrost.design.ui.components.ScrollContainer
import org.polyfrost.design.ui.components.Switch
import org.polyfrost.design.ui.components.Text
import org.polyfrost.design.ui.components.TextButton
import org.polyfrost.design.ui.components.TextField
import org.polyfrost.design.ui.theme.PolyTheme
import org.polyfrost.oneconfig.api.ui.v1.ExperimentalOneConfigUiApi
import org.polyfrost.oneconfig.api.ui.v1.OneConfigUI
import org.polyfrost.oneconfig.api.ui.v1.page.OneConfigDestination
import org.polyfrost.oneconfig.api.ui.v1.page.OneConfigPages
import org.polyfrost.polyplus.PolyPlusConstants
import org.polyfrost.polyplus.client.gui.OverlayScreen
import org.polyfrost.polyplus.client.gui.SocialControlBackground
import org.polyfrost.polyplus.client.gui.SocialFieldShape
import org.polyfrost.polyplus.client.gui.SocialTextSecondary
import java.awt.image.BufferedImage
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class FrostMapScreen(previous: Screen?) : OverlayScreen(previous) {
    @Composable
    override fun content(onClose: () -> Unit) {
        val mc = Minecraft.getInstance()
        val player = mc.player
        val world = FrostWorldIdentity.current(mc)
        val theme = PolyTheme.current
        val accent = PolyTheme.accent

        var viewCenterX by remember { mutableDoubleStateOf(player?.x ?: 0.0) }
        var viewCenterZ by remember { mutableDoubleStateOf(player?.z ?: 0.0) }
        var blocksPerPixel by remember { mutableDoubleStateOf(1.0) }
        var canvasSize by remember { mutableStateOf(IntSize(480, 360)) }
        var hoverCoords by remember { mutableStateOf<Pair<Int, Int>?>(null) }
        var selectedCoords by remember { mutableStateOf<Pair<Int, Int>?>(null) }
        var searchQuery by remember { mutableStateOf("") }
        var layerMode by remember { mutableIntStateOf(FrostMapConfig.caveModeState.intValue) }
        var waypointTick by remember { mutableIntStateOf(FrostWaypointStore.revision) }
        var tileTick by remember { mutableIntStateOf(FrostMapTiles.tileRevision) }
        var mapBitmap by remember { mutableStateOf<ImageBitmap?>(null) }

        val shapeValue = FrostMapConfig.minimapShapeState.intValue
        val sizeValue = FrostMapConfig.minimapSizeState.floatValue
        val caveLayerActive = FrostMapTiles.isCaveActive(layerMode)

        val imgW = (canvasSize.width / 2).coerceIn(180, 640)
        val imgH = (canvasSize.height / 2).coerceIn(140, 480)
        val awtBuffer = remember(imgW, imgH) { BufferedImage(imgW, imgH, BufferedImage.TYPE_INT_ARGB) }

        LaunchedEffect(Unit) {
            while (true) {
                waypointTick = FrostWaypointStore.revision
                tileTick = FrostMapTiles.tileRevision
                delay(180L)
            }
        }

        LaunchedEffect(viewCenterX, viewCenterZ, blocksPerPixel, imgW, imgH, tileTick, layerMode) {
            val scaleFactorX = if (canvasSize.width > 0) canvasSize.width.toDouble() / imgW.toDouble() else 2.0
            val scaleFactorZ = if (canvasSize.height > 0) canvasSize.height.toDouble() / imgH.toDouble() else 2.0
            FrostMapTiles.renderFullMapTo(
                img = awtBuffer,
                centerX = viewCenterX,
                centerZ = viewCenterZ,
                blocksPerPixel = blocksPerPixel * scaleFactorX,
                overrideLayerMode = layerMode,
                blocksPerPixelZ = blocksPerPixel * scaleFactorZ,
            )
            mapBitmap = PolyBitmap.fromAwt(awtBuffer).asComposeImageBitmap()
        }

        val allWaypoints = remember(waypointTick, world?.id, world?.dimension) {
            FrostWaypointStore.inCurrentDimension()
        }
        val filteredWaypoints = remember(allWaypoints, searchQuery) {
            val q = searchQuery.trim()
            if (q.isEmpty()) allWaypoints else allWaypoints.filter { it.name.contains(q, ignoreCase = true) }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xD8050B16))
                .padding(18.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(PolyTheme.shape(16.dp))
                    .background(theme.pageBackground)
                    .border(1.dp, theme.borderColor, PolyTheme.shape(16.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Header Toolbar
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "Frost World Map",
                                style = theme.typography.title,
                            )
                            world?.let {
                                Box(
                                    modifier = Modifier
                                        .clip(PolyTheme.shape(6.dp))
                                        .background(accent.copy(alpha = 0.16f))
                                        .padding(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        "${it.displayName} • ${FrostWorldIdentity.dimensionLabel(it.dimension)}${if (caveLayerActive) " • Cave" else ""}",
                                        color = if (caveLayerActive) Color(0xFFFBBF24) else accent,
                                        style = theme.typography.small,
                                    )
                                }
                            }
                        }
                        Text(
                            "Drag to pan • Scroll to zoom • Click to select • Double-click to add waypoint",
                            color = theme.textColorSecondary,
                            style = theme.typography.small,
                        )
                    }

                    val layerText = when (layerMode) {
                        1 -> "Layer: Cave"
                        2 -> "Layer: Surface"
                        else -> if (caveLayerActive) "Auto: Cave" else "Auto: Surface"
                    }
                    TextButton(
                        layerText,
                        {
                            val next = (layerMode + 1) % 3
                            layerMode = next
                            FrostMapConfig.updateCaveMode(next)
                            FrostMapTiles.sampleAreaImmediate(mc, FrostMapTiles.isCaveActive(next))
                        },
                        style = if (caveLayerActive) ControlStyle.Primary else ControlStyle.Secondary,
                        size = ControlSize.Regular,
                    )
                    TextButton(
                        "Center",
                        {
                            player?.let {
                                viewCenterX = it.x
                                viewCenterZ = it.z
                            }
                        },
                        style = ControlStyle.Secondary,
                        size = ControlSize.Regular,
                    )
                    TextButton(
                        "-",
                        { blocksPerPixel = (blocksPerPixel * 1.35).coerceIn(0.2, 8.0) },
                        style = ControlStyle.Secondary,
                        size = ControlSize.Regular,
                    )
                    TextButton(
                        "+",
                        { blocksPerPixel = (blocksPerPixel / 1.35).coerceIn(0.2, 8.0) },
                        style = ControlStyle.Secondary,
                        size = ControlSize.Regular,
                    )
                    TextButton(
                        "+ Waypoint",
                        {
                            val tx = selectedCoords?.first ?: player?.blockX ?: 0
                            val ty = player?.blockY ?: 64
                            val tz = selectedCoords?.second ?: player?.blockZ ?: 0
                            mc.execute {
                                //? if >= 26.2 {
                                mc.gui.setScreen(FrostWaypointDialogScreen(this@FrostMapScreen, tx, ty, tz, null))
                                //?} else {
                                /*mc.setScreen(FrostWaypointDialogScreen(this@FrostMapScreen, tx, ty, tz, null))
                                *///?}
                            }
                        },
                        style = ControlStyle.Primary,
                        size = ControlSize.Regular,
                    )
                    TextButton(
                        "Settings",
                        {
                            OneConfigUI.open(
                                OneConfigDestination.ModConfig(OneConfigPages.modConfig("${PolyPlusConstants.ID}-map.json")),
                            )
                        },
                        style = ControlStyle.Secondary,
                        size = ControlSize.Regular,
                    )
                    TextButton(
                        "Close",
                        onClose,
                        style = ControlStyle.Secondary,
                        size = ControlSize.Regular,
                    )
                }

                // Main Map + Waypoints Sidebar
                Row(
                    Modifier.fillMaxWidth().weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Interactive Map Surface
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(PolyTheme.shape(12.dp))
                            .background(Color(0xFF070E1A))
                            .border(1.dp, theme.borderColor, PolyTheme.shape(12.dp))
                            .onSizeChanged { canvasSize = it }
                            .pointerInput(Unit) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    viewCenterX -= dragAmount.x * blocksPerPixel
                                    viewCenterZ -= dragAmount.y * blocksPerPixel
                                }
                            }
                            .pointerInput(canvasSize, viewCenterX, viewCenterZ, blocksPerPixel) {
                                detectTapGestures(
                                    onTap = { pos ->
                                        val wx = floor(viewCenterX + (pos.x - canvasSize.width / 2.0) * blocksPerPixel).toInt()
                                        val wz = floor(viewCenterZ + (pos.y - canvasSize.height / 2.0) * blocksPerPixel).toInt()
                                        selectedCoords = wx to wz
                                    },
                                    onDoubleTap = { pos ->
                                        val wx = floor(viewCenterX + (pos.x - canvasSize.width / 2.0) * blocksPerPixel).toInt()
                                        val wz = floor(viewCenterZ + (pos.y - canvasSize.height / 2.0) * blocksPerPixel).toInt()
                                        val wy = player?.blockY ?: 64
                                        selectedCoords = wx to wz
                                        mc.execute {
                                            //? if >= 26.2 {
                                            mc.gui.setScreen(FrostWaypointDialogScreen(this@FrostMapScreen, wx, wy, wz, null))
                                            //?} else {
                                            /*mc.setScreen(FrostWaypointDialogScreen(this@FrostMapScreen, wx, wy, wz, null))
                                            *///?}
                                        }
                                    },
                                )
                            }
                            .pointerInput(canvasSize, viewCenterX, viewCenterZ, blocksPerPixel) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val pos = event.changes.firstOrNull()?.position
                                        if (pos != null) {
                                            val wx = floor(viewCenterX + (pos.x - canvasSize.width / 2.0) * blocksPerPixel).toInt()
                                            val wz = floor(viewCenterZ + (pos.y - canvasSize.height / 2.0) * blocksPerPixel).toInt()
                                            hoverCoords = wx to wz
                                        }
                                        if (event.type == PointerEventType.Scroll) {
                                            val delta = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                                            if (delta > 0f) {
                                                blocksPerPixel = (blocksPerPixel * 1.18).coerceIn(0.2, 8.0)
                                            } else if (delta < 0f) {
                                                blocksPerPixel = (blocksPerPixel / 1.18).coerceIn(0.2, 8.0)
                                            }
                                        }
                                    }
                                }
                            },
                    ) {
                        mapBitmap?.let { bmp ->
                            Image(
                                bitmap = bmp,
                                contentDescription = "World Map",
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.FillBounds,
                                filterQuality = FilterQuality.None,
                            )
                        }

                        Canvas(Modifier.fillMaxSize()) {
                            val halfW = size.width / 2f
                            val halfH = size.height / 2f

                            // Selected click target reticle
                            selectedCoords?.let { (sx, sz) ->
                                val px = halfW + ((sx + 0.5 - viewCenterX) / blocksPerPixel).toFloat()
                                val py = halfH + ((sz + 0.5 - viewCenterZ) / blocksPerPixel).toFloat()
                                drawCircle(
                                    color = Color(0xFF38BDF8),
                                    radius = 9f,
                                    center = Offset(px, py),
                                    style = Stroke(width = 2f),
                                )
                            }

                            // Waypoints
                            for (wp in allWaypoints) {
                                val px = halfW + ((wp.x + 0.5 - viewCenterX) / blocksPerPixel).toFloat()
                                val py = halfH + ((wp.z + 0.5 - viewCenterZ) / blocksPerPixel).toFloat()
                                if (px < -20f || px > size.width + 20f || py < -20f || py > size.height + 20f) continue
                                val alpha = if (wp.enabled) 1f else 0.35f
                                drawWaypointGlyph(px, py, wp.icon, wp.colorRgb, unit = 1.6f, alpha = alpha)
                            }

                            // Player position chevron
                            player?.let { p ->
                                val px = halfW + ((p.x - viewCenterX) / blocksPerPixel).toFloat()
                                val py = halfH + ((p.z - viewCenterZ) / blocksPerPixel).toFloat()
                                val angle = FrostMapProjection.playerArrowAngleRad(p.yRot, rotateWithPlayer = false)
                                val r = 9f
                                val tip = Offset(px + (cos(angle) * r).toFloat(), py + (sin(angle) * r).toFloat())
                                val left = Offset(px + (cos(angle + 2.4) * r).toFloat(), py + (sin(angle + 2.4) * r).toFloat())
                                val right = Offset(px + (cos(angle - 2.4) * r).toFloat(), py + (sin(angle - 2.4) * r).toFloat())
                                val chevron = Path().apply {
                                    moveTo(tip.x, tip.y)
                                    lineTo(left.x, left.y)
                                    lineTo(px, py)
                                    lineTo(right.x, right.y)
                                    close()
                                }
                                drawPath(chevron, color = Color.White)
                                drawPath(chevron, color = Color(0xFF040914), style = Stroke(width = 1.5f))
                            }
                        }

                        // Waypoint labels overlay
                        Box(Modifier.fillMaxSize()) {
                            // Bottom Coordinate Strip
                            val cursorText = hoverCoords?.let { "Cursor: ${it.first}, ${it.second}" } ?: "Cursor: --"
                            val playerText = player?.let { "You: ${it.blockX}, ${it.blockY}, ${it.blockZ}" } ?: ""
                            val selectedText = selectedCoords?.let { " • Selected: ${it.first}, ${it.second}" } ?: ""
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(10.dp)
                                    .clip(PolyTheme.shape(8.dp))
                                    .background(Color(0xCC060D1A))
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Text(
                                    "$cursorText  •  $playerText$selectedText  •  ${FrostMapTiles.exploredChunkCount(caveLayerActive)} chunks",
                                    color = Color(0xFFE0F2FE),
                                    style = theme.typography.small,
                                )
                            }
                        }
                    }

                    // Waypoints Manager Sidebar
                    Column(
                        modifier = Modifier
                            .width(295.dp)
                            .fillMaxHeight()
                            .clip(PolyTheme.shape(12.dp))
                            .background(theme.componentBackground)
                            .border(1.dp, theme.borderColor, PolyTheme.shape(12.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "Waypoints (${allWaypoints.size})",
                                style = theme.typography.body.copy(fontWeight = FontWeight.SemiBold),
                            )
                            selectedCoords?.let { (sx, sz) ->
                                TextButton(
                                    "Add ($sx, $sz)",
                                    {
                                        val sy = player?.blockY ?: 64
                                        mc.execute {
                                            //? if >= 26.2 {
                                            mc.gui.setScreen(FrostWaypointDialogScreen(this@FrostMapScreen, sx, sy, sz, null))
                                            //?} else {
                                            /*mc.setScreen(FrostWaypointDialogScreen(this@FrostMapScreen, sx, sy, sz, null))
                                            *///?}
                                        }
                                    },
                                    style = ControlStyle.Primary,
                                    size = ControlSize.Compact,
                                )
                            }
                        }

                        TextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = "Search waypoints...",
                            size = ControlSize.Compact,
                        )

                        ScrollContainer(rememberScrollState(), Modifier.fillMaxWidth().weight(1f), scrollbar = false) {
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (filteredWaypoints.isEmpty()) {
                                    Text(
                                        if (allWaypoints.isEmpty()) {
                                            "No waypoints saved in this world yet.\nPress F + H to name one, F + J for instant, or double-click the map."
                                        } else {
                                            "No waypoints match \"$searchQuery\"."
                                        },
                                        color = theme.textColorSecondary,
                                        style = theme.typography.small,
                                        modifier = Modifier.padding(top = 8.dp),
                                    )
                                } else {
                                    filteredWaypoints.forEach { wp ->
                                        val dist = player?.let {
                                            val dx = wp.x + 0.5 - it.x
                                            val dy = wp.y + 0.5 - it.y
                                            val dz = wp.z + 0.5 - it.z
                                            "${sqrt(dx * dx + dy * dy + dz * dz).roundToInt()}m"
                                        } ?: ""
                                        WaypointRowCard(
                                            waypoint = wp,
                                            distanceText = dist,
                                            onFocus = {
                                                viewCenterX = wp.x + 0.5
                                                viewCenterZ = wp.z + 0.5
                                                selectedCoords = wp.x to wp.z
                                            },
                                            onToggle = { FrostWaypointStore.toggle(wp.id) },
                                            onEdit = {
                                                mc.execute {
                                                    //? if >= 26.2 {
                                                    mc.gui.setScreen(
                                                        FrostWaypointDialogScreen(
                                                            this@FrostMapScreen,
                                                            wp.x,
                                                            wp.y,
                                                            wp.z,
                                                            wp,
                                                        ),
                                                    )
                                                    //?} else {
                                                    /*mc.setScreen(
                                                        FrostWaypointDialogScreen(
                                                            this@FrostMapScreen,
                                                            wp.x,
                                                            wp.y,
                                                            wp.z,
                                                            wp,
                                                        ),
                                                    )
                                                    *///?}
                                                }
                                            },
                                            onDelete = { FrostWaypointStore.remove(wp.id) },
                                        )
                                    }
                                }
                            }
                        }

                        // Minimap Quick Customize Strip
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(SocialFieldShape)
                                .background(SocialControlBackground)
                                .border(1.dp, theme.borderColor.copy(alpha = 0.6f), SocialFieldShape)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                "Minimap Customize",
                                style = theme.typography.small.copy(fontWeight = FontWeight.SemiBold),
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                TextButton(
                                    if (shapeValue == 1) "Shape: Circle" else "Shape: Square",
                                    { FrostMapConfig.updateMinimapShape(if (shapeValue == 1) 0 else 1) },
                                    style = ControlStyle.Secondary,
                                    size = ControlSize.Compact,
                                )
                                Spacer(Modifier.weight(1f))
                                TextButton(
                                    "-",
                                    { FrostMapConfig.updateMinimapSize(sizeValue - 8f) },
                                    style = ControlStyle.Secondary,
                                    size = ControlSize.Compact,
                                )
                                Text(
                                    "${sizeValue.roundToInt()}px",
                                    color = theme.textColorSecondary,
                                    style = theme.typography.small,
                                )
                                TextButton(
                                    "+",
                                    { FrostMapConfig.updateMinimapSize(sizeValue + 8f) },
                                    style = ControlStyle.Secondary,
                                    size = ControlSize.Compact,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun WaypointRowCard(
        waypoint: FrostWaypoint,
        distanceText: String,
        onFocus: () -> Unit,
        onToggle: () -> Unit,
        onEdit: () -> Unit,
        onDelete: () -> Unit,
    ) {
        val theme = PolyTheme.current
        val dotColor = Color((waypoint.colorRgb and 0xFFFFFF) or 0xFF000000.toInt())

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(SocialFieldShape)
                .background(SocialControlBackground)
                .border(1.dp, theme.borderColor.copy(alpha = 0.6f), SocialFieldShape)
                .clickable(onClick = onFocus)
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Canvas(modifier = Modifier.size(16.dp)) {
                    val alpha = if (waypoint.enabled) 1f else 0.35f
                    drawWaypointGlyph(
                        cx = size.width / 2f,
                        cy = size.height / 2f,
                        iconId = waypoint.icon,
                        colorRgb = waypoint.colorRgb,
                        unit = size.minDimension / FrostWaypointIcons.PADDED_GRID,
                        alpha = alpha,
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    val iconLabel = FrostWaypointIcons.specFor(waypoint.icon).label
                    Text(
                        waypoint.name,
                        color = if (waypoint.enabled) theme.textColor else theme.textColorSecondary,
                        style = theme.typography.body.copy(fontWeight = FontWeight.Medium),
                    )
                    Text(
                        "$iconLabel • ${waypoint.x}, ${waypoint.y}, ${waypoint.z}  •  $distanceText",
                        color = SocialTextSecondary,
                        style = theme.typography.small,
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TextButton(
                    if (waypoint.enabled) "Hide" else "Show",
                    onToggle,
                    style = ControlStyle.Secondary,
                    size = ControlSize.Compact,
                )
                TextButton(
                    "Edit",
                    onEdit,
                    style = ControlStyle.Secondary,
                    size = ControlSize.Compact,
                )
                Spacer(Modifier.weight(1f))
                TextButton(
                    "Delete",
                    onDelete,
                    style = ControlStyle.Secondary,
                    size = ControlSize.Compact,
                )
            }
        }
    }
}

class FrostWaypointDialogScreen(
    previous: Screen?,
    private val initialX: Int,
    private val initialY: Int,
    private val initialZ: Int,
    private val editing: FrostWaypoint? = null,
) : OverlayScreen(previous) {
    @Composable
    override fun content(onClose: () -> Unit) {
        val theme = PolyTheme.current
        val world = FrostWorldIdentity.current()
        var nameText by remember { mutableStateOf(editing?.name ?: "") }
        var xText by remember { mutableStateOf((editing?.x ?: initialX).toString()) }
        var yText by remember { mutableStateOf((editing?.y ?: initialY).toString()) }
        var zText by remember { mutableStateOf((editing?.z ?: initialZ).toString()) }
        var selectedColor by remember {
            mutableIntStateOf(editing?.colorRgb ?: FrostWaypointStore.nextPresetColor())
        }
        var selectedIcon by remember {
            mutableStateOf(FrostWaypointIcons.normalize(editing?.icon))
        }
        var beamEnabled by remember { mutableStateOf(editing?.beam ?: true) }
        var errorText by remember { mutableStateOf<String?>(null) }
        val focusRequester = remember { FocusRequester() }

        LaunchedEffect(Unit) {
            focusRequester.requestFocus()
        }

        fun submit() {
            val px = xText.trim().toIntOrNull()
            val py = yText.trim().toIntOrNull()
            val pz = zText.trim().toIntOrNull()
            if (px == null || py == null || pz == null) {
                errorText = "Coordinates must be whole numbers."
                return
            }
            val finalName = nameText.trim().ifEmpty { FrostWaypointStore.nextAutoName() }
            if (editing != null) {
                FrostWaypointStore.update(
                    editing.copy(
                        name = finalName,
                        x = px,
                        y = py,
                        z = pz,
                        colorRgb = selectedColor,
                        icon = selectedIcon,
                        beam = beamEnabled,
                    ),
                )
            } else {
                FrostWaypointStore.add(
                    name = finalName,
                    x = px,
                    y = py,
                    z = pz,
                    colorRgb = selectedColor,
                    icon = selectedIcon,
                    beam = beamEnabled,
                )
                FrostMapController.showToast("Saved \"$finalName\" ($px, $py, $pz)")
            }
            onClose()
        }

        ModalDialog(onDismiss = onClose, width = 430.dp, dismissOnScrim = true, scrollBody = false) {
            DialogBody {
                DialogTitle(if (editing == null) "Create Waypoint" else "Edit Waypoint")
                world?.let {
                    Text(
                        "${it.displayName} • ${FrostWorldIdentity.dimensionLabel(it.dimension)}",
                        color = theme.textColorSecondary,
                        style = theme.typography.small,
                    )
                }

                TextField(
                    value = nameText,
                    onValueChange = {
                        nameText = it
                        errorText = null
                    },
                    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    label = "Waypoint Name",
                    placeholder = FrostWaypointStore.nextAutoName(),
                    size = ControlSize.Compact,
                    maxLength = 48,
                    onSubmit = { submit() },
                )

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextField(
                        value = xText,
                        onValueChange = { xText = it; errorText = null },
                        modifier = Modifier.weight(1f),
                        label = "X",
                        size = ControlSize.Compact,
                        onSubmit = { submit() },
                    )
                    TextField(
                        value = yText,
                        onValueChange = { yText = it; errorText = null },
                        modifier = Modifier.weight(1f),
                        label = "Y",
                        size = ControlSize.Compact,
                        onSubmit = { submit() },
                    )
                    TextField(
                        value = zText,
                        onValueChange = { zText = it; errorText = null },
                        modifier = Modifier.weight(1f),
                        label = "Z",
                        size = ControlSize.Compact,
                        onSubmit = { submit() },
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Icon (${FrostWaypointIcons.specFor(selectedIcon).label})",
                        color = theme.textColorSecondary,
                        style = theme.typography.small,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FrostWaypointIcons.PRESETS.forEach { spec ->
                            val isSelected = spec.id == selectedIcon
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(PolyTheme.shape(7.dp))
                                    .background(
                                        if (isSelected) Color((selectedColor and 0xFFFFFF) or 0x33000000) else SocialControlBackground,
                                    )
                                    .border(
                                        width = if (isSelected) 1.6.dp else 1.dp,
                                        color = if (isSelected) PolyTheme.accent else theme.borderColor.copy(alpha = 0.6f),
                                        shape = PolyTheme.shape(7.dp),
                                    )
                                    .clickable { selectedIcon = spec.id },
                                contentAlignment = Alignment.Center,
                            ) {
                                Canvas(modifier = Modifier.size(16.dp)) {
                                    drawWaypointGlyph(
                                        cx = size.width / 2f,
                                        cy = size.height / 2f,
                                        iconId = spec.id,
                                        colorRgb = if (isSelected) selectedColor else 0xE2E8F0,
                                        unit = size.minDimension / FrostWaypointIcons.PADDED_GRID,
                                    )
                                }
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Color", color = theme.textColorSecondary, style = theme.typography.small)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FrostWaypointStore.PRESET_COLORS.forEach { rgb ->
                            val isSelected = (rgb and 0xFFFFFF) == (selectedColor and 0xFFFFFF)
                            Box(
                                modifier = Modifier
                                    .size(if (isSelected) 24.dp else 20.dp)
                                    .clip(CircleShape)
                                    .background(Color((rgb and 0xFFFFFF) or 0xFF000000.toInt()))
                                    .border(
                                        width = if (isSelected) 2.5.dp else 1.dp,
                                        color = if (isSelected) Color.White else Color(0x66000000),
                                        shape = CircleShape,
                                    )
                                    .clickable { selectedColor = rgb },
                            )
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Show 3D Beacon Beam", style = theme.typography.body)
                    Switch(beamEnabled, { beamEnabled = it })
                }

                errorText?.let {
                    Text(it, color = Color(0xFFF87171), style = theme.typography.small)
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        "Cancel",
                        onClose,
                        modifier = Modifier.weight(1f),
                        style = ControlStyle.Secondary,
                        size = ControlSize.Large,
                    )
                    TextButton(
                        if (editing == null) "Save Waypoint" else "Update",
                        { submit() },
                        modifier = Modifier.weight(1f),
                        style = ControlStyle.Primary,
                        size = ControlSize.Large,
                    )
                }
            }
        }
    }

    @Composable
    private fun ColumnScope.DialogBody(content: @Composable ColumnScope.() -> Unit) {
        Column(
            Modifier.fillMaxWidth().padding(4.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

private fun DrawScope.drawWaypointGlyph(
    cx: Float,
    cy: Float,
    iconId: String,
    colorRgb: Int,
    unit: Float,
    alpha: Float = 1f,
) {
    val rects = FrostWaypointIcons.glyphRects(iconId)
    val origin = FrostWaypointIcons.PADDED_GRID / 2f
    val inkColor = Color(0xFF040914).copy(alpha = alpha)
    val fillColor = Color((colorRgb and 0xFFFFFF) or 0xFF000000.toInt()).copy(alpha = alpha)
    var i = 0
    while (i < rects.ink.size) {
        val x0 = cx + (rects.ink[i] - origin) * unit
        val y0 = cy + (rects.ink[i + 1] - origin) * unit
        val rw = (rects.ink[i + 2] - rects.ink[i]) * unit
        val rh = (rects.ink[i + 3] - rects.ink[i + 1]) * unit
        drawRect(inkColor, Offset(x0, y0), ComposeSize(rw, rh))
        i += 4
    }
    i = 0
    while (i < rects.fill.size) {
        val x0 = cx + (rects.fill[i] - origin) * unit
        val y0 = cy + (rects.fill[i + 1] - origin) * unit
        val rw = (rects.fill[i + 2] - rects.fill[i]) * unit
        val rh = (rects.fill[i + 3] - rects.fill[i + 1]) * unit
        drawRect(fillColor, Offset(x0, y0), ComposeSize(rw, rh))
        i += 4
    }
}
//?}
