//? if > 1.8.9 {
@file:OptIn(ExperimentalOneConfigUiApi::class)

package org.polyfrost.polyplus.client.map

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import net.minecraft.client.Minecraft
import org.polyfrost.compose.composables.NodeBox
import org.polyfrost.compose.composables.NodeCanvas
import org.polyfrost.compose.composables.NodeColumn
import org.polyfrost.compose.composables.PolyModifier
import org.polyfrost.compose.composables.align
import org.polyfrost.compose.composables.padding
import org.polyfrost.compose.composables.size
import org.polyfrost.compose.layout.PolyAlign
import org.polyfrost.compose.render.FilterQuality
import org.polyfrost.compose.render.PolyBitmap
import org.polyfrost.compose.render.PolyColor
import org.polyfrost.compose.render.PolyPath
import org.polyfrost.compose.render.RenderContext
import org.polyfrost.oneconfig.api.hud.v1.Hud
import org.polyfrost.oneconfig.api.hud.v1.HudAnchor
import org.polyfrost.oneconfig.api.hud.v1.HudManager
import org.polyfrost.oneconfig.api.hud.v1.Section
import org.polyfrost.oneconfig.api.ui.v1.ExperimentalOneConfigUiApi
import org.polyfrost.polyplus.client.lobby.LobbyScene
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private const val UPDATE_NANOS = 16_000_000L
private const val ROTATED_SAMPLE_SIZE = 144
private const val BORDER_WIDTH = 1.6f
private const val DEFAULT_MARGIN = 10f

class FrostMinimapHud : Hud(
    id = "frost_minimap.json",
    title = "Minimap",
    category = Category.INFO,
) {
    override val description: String
        get() = "Frost Client side minimap with automatic cave slicing and per-world waypoints."

    override val searchTags: List<String>
        get() = listOf("map", "minimap", "waypoint", "frost", "coords", "cave")

    private data class MinimapSnapshot(
        val liveInWorld: Boolean,
        val atlas: FrostMapTiles.MinimapAtlas?,
        val rotatedBitmap: PolyBitmap?,
        val coordLine: String,
        val coordWidthPx: Float,
        val caveActive: Boolean,
        val playerX: Double,
        val playerZ: Double,
        val playerYawDeg: Float,
        val radiusBlocks: Int,
        val rotateMap: Boolean,
        val circular: Boolean,
        val roundness: Float,
        val size: Float,
        val opacity: Float,
        val borderStyle: Int,
        val showCompass: Boolean,
        val showChunkGrid: Boolean,
        val showCoordinates: Boolean,
        val showWaypoints: Boolean,
    )

    private var state = mutableStateOf<MinimapSnapshot?>(null)

    init {
        showBackground = false
        padLeft = 0f
        padRight = 0f
        padTop = 0f
        padBottom = 0f
    }

    override fun updateFrequency(): Long = UPDATE_NANOS

    override fun defaultPosition(): Pair<Float, Float> =
        presetCoordinates(FrostMapConfig.minimapPosition)

    fun presetCoordinates(preset: Int): Pair<Float, Float> {
        val screenW = HudManager.guiScreenWidth.takeIf { it > 0f } ?: 640f
        val screenH = HudManager.guiScreenHeight.takeIf { it > 0f } ?: 360f
        val scale = textScale.coerceAtLeast(0.5f)
        val approxSide = FrostMapConfig.minimapSize.coerceIn(72f, 220f) * scale + 6f * scale
        val w = scaledWidth.takeIf { it > 10f } ?: approxSide
        val h = scaledHeight.takeIf { it > 10f } ?: (approxSide + if (FrostMapConfig.showCoordinates) 18f * scale else 0f)
        return when (preset) {
            1 -> DEFAULT_MARGIN to DEFAULT_MARGIN
            2 -> (screenW - w - DEFAULT_MARGIN).coerceAtLeast(DEFAULT_MARGIN) to
                (screenH - h - DEFAULT_MARGIN).coerceAtLeast(DEFAULT_MARGIN)
            3 -> DEFAULT_MARGIN to (screenH - h - DEFAULT_MARGIN).coerceAtLeast(DEFAULT_MARGIN)
            else -> (screenW - w - DEFAULT_MARGIN).coerceAtLeast(DEFAULT_MARGIN) to DEFAULT_MARGIN
        }
    }

    companion object {
        fun applyPositionPreset(preset: Int) {
            val anchor = when (preset) {
                1 -> HudAnchor.TopLeft
                2 -> HudAnchor.BottomRight
                3 -> HudAnchor.BottomLeft
                else -> HudAnchor.TopRight
            }
            val sec = when (preset) {
                1 -> Section.TopLeft
                2 -> Section.BottomRight
                3 -> Section.BottomLeft
                else -> Section.TopRight
            }
            HudManager.instances().filterIsInstance<FrostMinimapHud>().forEach { hud ->
                runCatching {
                    hud.withSystemPosition {
                        hud.clearAnchor()
                        hud.dropMergeLinks()
                        hud.section = sec
                        hud.pinCorner(anchor)
                        val (px, py) = hud.presetCoordinates(preset)
                        hud.setAbsolutePosition(px, py)
                    }
                    hud.save()
                }
            }
        }

        fun applyPositionPresetIfEdgePinned() {
            val preset = FrostMapConfig.minimapPosition.coerceIn(0, 3)
            HudManager.instances().filterIsInstance<FrostMinimapHud>().forEach { hud ->
                if (!hud.hasBeenMoved) {
                    runCatching {
                        hud.withSystemPosition {
                            val (px, py) = hud.presetCoordinates(preset)
                            hud.setAbsolutePosition(px, py)
                        }
                    }
                }
            }
        }
    }

    override fun shouldShow(): Boolean =
        FrostMapConfig.enabled && FrostMapConfig.minimapEnabled && (state.value != null || !isReal || HudManager.isEditing)

    override fun showByDefault(): Boolean = true

    override fun multipleInstancesAllowed(): Boolean = false

    override fun deletable(): Boolean = false

    override fun hasBackground(): Boolean = false

    override fun hasBorder(): Boolean = false

    override fun canMergeBackground(): Boolean = false

    override fun minimumSize(): Pair<Float, Float> = 72f to 72f

    override fun clone(): Hud = (super.clone() as FrostMinimapHud).also {
        it.state = mutableStateOf(null)
    }

    override fun update(): Boolean {
        if (!FrostMapConfig.enabled || !FrostMapConfig.minimapEnabled) {
            if (state.value != null) {
                state.value = null
                return true
            }
            return false
        }

        val mc = Minecraft.getInstance()
        val player = mc.player
        val level = mc.level
        val size = FrostMapConfig.minimapSize.coerceIn(72f, 220f)
        val radius = FrostMapConfig.minimapRadius.coerceIn(24f, 192f).roundToInt()
        val circular = FrostMapConfig.minimapShape == 1
        val roundness = FrostMapConfig.minimapRoundness.coerceIn(0f, 28f)
        val rotate = FrostMapConfig.rotateMinimap
        val opacity = FrostMapConfig.minimapOpacity.coerceIn(0.45f, 1.0f)
        val borderStyle = FrostMapConfig.minimapBorderStyle.coerceIn(0, 2)
        val showCompass = FrostMapConfig.showCompass
        val showChunkGrid = FrostMapConfig.showChunkGrid
        val showCoords = FrostMapConfig.showCoordinates
        val showWaypoints = FrostMapConfig.showWaypointsOnMinimap

        if (player == null || level == null || LobbyScene.terrainActive()) {
            if (!isReal || HudManager.isEditing) {
                val sampleCoord = "0, 64, 0"
                val w = measureMcText(mc, sampleCoord)
                val preview = MinimapSnapshot(
                    liveInWorld = false,
                    atlas = null,
                    rotatedBitmap = null,
                    coordLine = sampleCoord,
                    coordWidthPx = w,
                    caveActive = false,
                    playerX = 0.0,
                    playerZ = 0.0,
                    playerYawDeg = 0f,
                    radiusBlocks = radius,
                    rotateMap = rotate,
                    circular = circular,
                    roundness = roundness,
                    size = size,
                    opacity = opacity,
                    borderStyle = borderStyle,
                    showCompass = showCompass,
                    showChunkGrid = showChunkGrid,
                    showCoordinates = showCoords,
                    showWaypoints = showWaypoints,
                )
                if (state.value != preview) {
                    state.value = preview
                    return true
                }
                return false
            }
            if (state.value != null) {
                state.value = null
                return true
            }
            return false
        }

        val atlas = if (!rotate) {
            FrostMapTiles.getMinimapAtlas(player.x, player.z, radius, showChunkGrid)
        } else {
            null
        }
        val rotatedBmp = if (rotate) {
            FrostMapTiles.getRotatedMinimapBitmap(
                playerX = player.x,
                playerZ = player.z,
                yawDeg = player.yRot,
                radiusBlocks = radius,
                sizePx = ROTATED_SAMPLE_SIZE,
                showChunkGrid = showChunkGrid,
            )
        } else {
            null
        }

        val world = FrostWorldIdentity.current(mc)
        val caveNow = FrostMapTiles.isCaveActive()
        val dimTag = when (world?.dimension) {
            "minecraft:the_nether" -> " • Nether"
            "minecraft:the_end" -> " • End"
            else -> if (caveNow) " • Cave" else ""
        }
        val coords = "${player.blockX}, ${player.blockY}, ${player.blockZ}$dimTag"
        val coordWidth = measureMcText(mc, coords)

        val next = MinimapSnapshot(
            liveInWorld = true,
            atlas = atlas,
            rotatedBitmap = rotatedBmp,
            coordLine = coords,
            coordWidthPx = coordWidth,
            caveActive = caveNow,
            playerX = player.x,
            playerZ = player.z,
            playerYawDeg = player.yRot,
            radiusBlocks = radius,
            rotateMap = rotate,
            circular = circular,
            roundness = roundness,
            size = size,
            opacity = opacity,
            borderStyle = borderStyle,
            showCompass = showCompass,
            showChunkGrid = showChunkGrid,
            showCoordinates = showCoords,
            showWaypoints = showWaypoints,
        )
        val prev = state.value
        val needsRecompose = prev == null ||
            prev.liveInWorld != next.liveInWorld ||
            prev.atlas !== next.atlas ||
            prev.rotatedBitmap !== next.rotatedBitmap ||
            prev.coordLine != next.coordLine ||
            prev.caveActive != next.caveActive ||
            prev.rotateMap != next.rotateMap ||
            prev.circular != next.circular ||
            prev.roundness != next.roundness ||
            prev.size != next.size ||
            prev.borderStyle != next.borderStyle ||
            prev.showCompass != next.showCompass ||
            prev.showCoordinates != next.showCoordinates ||
            prev.showWaypoints != next.showWaypoints
        state.value = next
        return needsRecompose
    }

    private fun measureMcText(mc: Minecraft, text: String): Float {
        //? if > 1.8.9 {
        return runCatching { mc.font.width(text).toFloat() }.getOrElse { text.length * 5.5f }
        //?} else {
        /*return text.length * 5.5f
        *///?}
    }

    @Composable
    override fun Content() {
        val snap = state.value ?: return
        val scale = textScale.coerceAtLeast(0.5f)
        val mapSide = snap.size * scale
        val cornerRadius = if (snap.circular) {
            mapSide / 2f
        } else {
            (snap.roundness * scale).coerceIn(0f, mapSide / 2f)
        }
        val centered = PolyModifier.align(PolyAlign.Center)

        NodeBox(modifier = PolyModifier.padding(3f * scale)) {
            NodeColumn(4f * scale) {
                NodeCanvas(centered.size(mapSide, mapSide)) { x, y, w, h ->
                    val outerShadow = PolyColor(0x5A020611)
                    val bgColor = when (snap.borderStyle) {
                        1 -> PolyColor(0xBC080E1A.toInt())
                        2 -> PolyColor(0xEE030712.toInt())
                        else -> PolyColor(0xE0060E1C.toInt())
                    }
                    val outerBorder = when {
                        snap.caveActive && snap.borderStyle == 0 -> PolyColor(0xDCF59E0B.toInt())
                        snap.borderStyle == 1 -> PolyColor(0xB4CBD5E1.toInt())
                        snap.borderStyle == 2 -> PolyColor(0xDC334155.toInt())
                        else -> PolyColor(0xE438BDF8.toInt())
                    }

                    // Soft drop shadow & crisp frame backing
                    rect(
                        x - 1.3f * scale,
                        y - 1.3f * scale,
                        w + 2.6f * scale,
                        h + 2.6f * scale,
                        outerShadow,
                        (cornerRadius + 1.3f * scale).coerceAtMost((w + 2.6f * scale) / 2f),
                    )
                    rect(x, y, w, h, bgColor, cornerRadius)

                    if (!snap.liveInWorld) {
                        drawEditorPreview(x, y, w, h, cornerRadius, outerBorder, snap, scale)
                    } else {
                        live {
                            drawLiveMinimapFrame(this, x, y, w, h, cornerRadius, outerBorder, snap, scale)
                        }
                    }
                }

                if (snap.showCoordinates) {
                    val coordTextScale = 0.80f * scale
                    val pillW = (snap.coordWidthPx * coordTextScale + 12f * scale).coerceAtLeast(52f * scale)
                    val pillH = 12.5f * scale
                    val coordFg = if (snap.caveActive) 0xFFFDE68A.toInt() else 0xFFE0F2FE.toInt()
                    val pillBorder = when {
                        snap.caveActive && snap.borderStyle == 0 -> PolyColor(0x88F59E0B.toInt())
                        snap.borderStyle == 1 -> PolyColor(0x6694A3B8.toInt())
                        snap.borderStyle == 2 -> PolyColor(0x771E293B.toInt())
                        else -> PolyColor(0x7738BDF8.toInt())
                    }
                    NodeCanvas(centered.size(pillW, pillH)) { px, py, pw, ph ->
                        rect(px, py, pw, ph, PolyColor(0xCC060D1A.toInt()), ph / 2f)
                        rectStroke(px, py, pw, ph, pillBorder, 0.9f * scale, ph / 2f)
                        val textX = px + (pw - snap.coordWidthPx * coordTextScale) / 2f
                        val textY = py + (ph - 7.5f * coordTextScale) / 2f
                        mcText(snap.coordLine, textX, textY, coordFg, shadow = true, scale = coordTextScale)
                    }
                }
            }
        }
    }

    private fun RenderContext.drawEditorPreview(
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        cornerRadius: Float,
        outerBorder: PolyColor,
        snap: MinimapSnapshot,
        scale: Float,
    ) {
        val inset = 1.5f * scale
        val innerRadius = (cornerRadius - inset).coerceAtLeast(0f)
        save()
        clipRRect(x + inset, y + inset, w - inset * 2f, h - inset * 2f, innerRadius)
        rect(x + inset, y + inset, w - inset * 2f, h - inset * 2f, PolyColor(0xFF0E1D33.toInt()), innerRadius)
        val cx = x + w / 2f
        val cy = y + h / 2f
        line(cx, y + inset, cx, y + h - inset, PolyColor(0x2838BDF8), 1f)
        line(x + inset, cy, x + w - inset, cy, PolyColor(0x2838BDF8), 1f)
        restore()
        rectStroke(x + 1f, y + 1f, w - 2f, h - 2f, PolyColor(0x88030712.toInt()), 1.4f * scale, (cornerRadius - 1f).coerceAtLeast(0f))
        rectStroke(x, y, w, h, outerBorder, BORDER_WIDTH * scale, cornerRadius)
        drawCompassBadges(x + w / 2f, y + h / 2f, w / 2f, cornerRadius, snap.circular, snap.rotateMap, 0f, snap.showCompass, scale)
        drawPlayerArrow(x + w / 2f, y + h / 2f, -Math.PI / 2.0, 5.4f * scale)
    }

    private fun drawLiveMinimapFrame(
        ctx: RenderContext,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        cornerRadius: Float,
        outerBorder: PolyColor,
        snap: MinimapSnapshot,
        scale: Float,
    ) {
        val mc = Minecraft.getInstance()
        val player = mc.player
        val partialTick = runCatching {
            //? if >= 1.21.4 {
            mc.deltaTracker.getGameTimeDeltaPartialTick(true)
            //?} else {
            /*mc.timer.getGameTimeDeltaPartialTick(true)
            *///?}
        }.getOrDefault(1f)

        val liveX = if (player != null) player.xo + (player.x - player.xo) * partialTick else snap.playerX
        val liveZ = if (player != null) player.zo + (player.z - player.zo) * partialTick else snap.playerZ
        val liveYaw = if (player != null) player.getViewYRot(partialTick) else snap.playerYawDeg

        val inset = 1.5f * scale
        val innerRadius = (cornerRadius - inset).coerceAtLeast(0f)
        val alphaByte = (snap.opacity * 255f).roundToInt().coerceIn(80, 255)
        val tint = PolyColor((alphaByte shl 24) or 0xFFFFFF)

        // GPU clipped terrain (zero pixel crawl or sharp corner leak)
        ctx.save()
        ctx.clipRRect(x + inset, y + inset, w - inset * 2f, h - inset * 2f, innerRadius)
        if (!snap.rotateMap) {
            val atlas = FrostMapTiles.getMinimapAtlas(liveX, liveZ, snap.radiusBlocks, snap.showChunkGrid) ?: snap.atlas
            if (atlas != null) {
                val u0 = ((liveX - snap.radiusBlocks - atlas.originX) / atlas.spanBlocks).toFloat().coerceIn(0f, 1f)
                val v0 = ((liveZ - snap.radiusBlocks - atlas.originZ) / atlas.spanBlocks).toFloat().coerceIn(0f, 1f)
                val u1 = ((liveX + snap.radiusBlocks - atlas.originX) / atlas.spanBlocks).toFloat().coerceIn(0f, 1f)
                val v1 = ((liveZ + snap.radiusBlocks - atlas.originZ) / atlas.spanBlocks).toFloat().coerceIn(0f, 1f)
                ctx.image(atlas.bitmap, x, y, w, h, u0, v0, u1, v1, tint, FilterQuality.Medium)
            }
        } else {
            val rotated = FrostMapTiles.getRotatedMinimapBitmap(
                playerX = liveX,
                playerZ = liveZ,
                yawDeg = liveYaw,
                radiusBlocks = snap.radiusBlocks,
                sizePx = ROTATED_SAMPLE_SIZE,
                showChunkGrid = snap.showChunkGrid,
            ) ?: snap.rotatedBitmap
            if (rotated != null) {
                ctx.image(rotated, x, y, w, h, 0f, 0f, 1f, 1f, tint, FilterQuality.Medium)
            }
        }

        // Subtle inner crosshair ticks & soft glass top rim
        val cx = x + w / 2f
        val cy = y + h / 2f
        val gridLine = PolyColor(0x1CBAE6FD)
        ctx.line(cx, y + 7f * scale, cx, y + h - 7f * scale, gridLine, 1f)
        ctx.line(x + 7f * scale, cy, x + w - 7f * scale, cy, gridLine, 1f)
        ctx.rect(x + inset, y + inset, w - inset * 2f, 2f * scale, PolyColor(0x18FFFFFF), 0f)
        ctx.restore()

        // Crisp double border frame
        ctx.rectStroke(x + 1f, y + 1f, w - 2f, h - 2f, PolyColor(0x88030712.toInt()), 1.4f * scale, (cornerRadius - 1f).coerceAtLeast(0f))
        ctx.rectStroke(x, y, w, h, outerBorder, BORDER_WIDTH * scale, cornerRadius)

        // Smooth live waypoint icons
        if (snap.showWaypoints) {
            ctx.drawLiveWaypoints(cx, cy, w / 2f, snap, liveX, liveZ, liveYaw, scale)
        }

        // Compact N / E / S / W labels around the rim
        ctx.drawCompassBadges(cx, cy, w / 2f, cornerRadius, snap.circular, snap.rotateMap, liveYaw, snap.showCompass, scale)

        // Smooth filled player arrow
        val arrowAngle = FrostMapProjection.playerArrowAngleRad(liveYaw, snap.rotateMap)
        ctx.drawPlayerArrow(cx, cy, arrowAngle, 5.4f * scale)
    }

    private fun RenderContext.drawLiveWaypoints(
        cx: Float,
        cy: Float,
        half: Float,
        snap: MinimapSnapshot,
        playerX: Double,
        playerZ: Double,
        yawDeg: Float,
        scale: Float,
    ) {
        val waypoints = FrostWaypointStore.visibleInCurrentDimension()
        if (waypoints.isEmpty()) return
        val radiusBlocks = snap.radiusBlocks.toFloat().coerceAtLeast(1f)
        val maxEdge = (half - 5f * scale).coerceAtLeast(4f)

        for (wp in waypoints) {
            val wx = (wp.x + 0.5) - playerX
            val wz = (wp.z + 0.5) - playerZ
            val projected = FrostMapProjection.worldDeltaToMinimapDelta(wx, wz, yawDeg, snap.rotateMap)
            val offset = FrostMapProjection.clampMinimapMarkerOffset(
                screenOffset = projected,
                radiusBlocks = radiusBlocks,
                halfMapPx = half,
                maxEdgePx = maxEdge,
                circular = snap.circular,
            )
            drawMinimapWaypointGlyph(cx + offset.x, cy + offset.y, wp.icon, wp.colorRgb, 0.70f * scale)
        }
    }

    private fun RenderContext.drawMinimapWaypointGlyph(
        cx: Float,
        cy: Float,
        iconId: String,
        colorRgb: Int,
        unit: Float,
    ) {
        val rects = FrostWaypointIcons.glyphRects(iconId)
        val origin = FrostWaypointIcons.PADDED_GRID / 2f
        val inkColor = PolyColor(0xEE040914.toInt())
        val fillColor = PolyColor((colorRgb and 0xFFFFFF) or (0xFF shl 24))
        var i = 0
        while (i < rects.ink.size) {
            val x0 = cx + (rects.ink[i] - origin) * unit
            val y0 = cy + (rects.ink[i + 1] - origin) * unit
            val rw = (rects.ink[i + 2] - rects.ink[i]) * unit
            val rh = (rects.ink[i + 3] - rects.ink[i + 1]) * unit
            rect(x0, y0, rw, rh, inkColor, 0f)
            i += 4
        }
        i = 0
        while (i < rects.fill.size) {
            val x0 = cx + (rects.fill[i] - origin) * unit
            val y0 = cy + (rects.fill[i + 1] - origin) * unit
            val rw = (rects.fill[i + 2] - rects.fill[i]) * unit
            val rh = (rects.fill[i + 3] - rects.fill[i + 1]) * unit
            rect(x0, y0, rw, rh, fillColor, 0f)
            i += 4
        }
    }

    private fun RenderContext.drawCompassBadges(
        cx: Float,
        cy: Float,
        half: Float,
        cornerRadius: Float,
        circular: Boolean,
        rotateMap: Boolean,
        yawDeg: Float,
        showAllCardinals: Boolean,
        scale: Float,
    ) {
        val baseAngle = FrostMapProjection.compassNorthAngleRad(yawDeg, rotateMap)
        val edgeInset = 4.2f * scale
        val mc = Minecraft.getInstance()

        if (showAllCardinals) {
            val subLabels = arrayOf("E", "S", "W")
            val subAngles = doubleArrayOf(baseAngle + Math.PI / 2.0, baseAngle + Math.PI, baseAngle - Math.PI / 2.0)
            for (i in 0..2) {
                val (px, py) = projectToEdge(cx, cy, half - edgeInset, cornerRadius, circular, subAngles[i])
                drawTinyCompassPill(mc, px, py, subLabels[i], isNorth = false, scale = scale)
            }
        }

        val (nx, ny) = projectToEdge(cx, cy, half - edgeInset, cornerRadius, circular, baseAngle)
        drawTinyCompassPill(mc, nx, ny, "N", isNorth = true, scale = scale)
    }

    private fun RenderContext.drawTinyCompassPill(
        mc: Minecraft,
        cx: Float,
        cy: Float,
        letter: String,
        isNorth: Boolean,
        scale: Float,
    ) {
        val badgeSize = if (isNorth) 7.4f * scale else 6.8f * scale
        val half = badgeSize / 2f
        val bgColor = if (isNorth) PolyColor(0xEBDC2626.toInt()) else PolyColor(0xD4060E1C.toInt())
        val rimColor = if (isNorth) PolyColor(0xF0040914.toInt()) else PolyColor(0xB0334155.toInt())
        val textColor = if (isNorth) 0xFFFFFFFF.toInt() else 0xFFE2E8F0.toInt()
        val textScale = if (isNorth) 0.50f * scale else 0.46f * scale
        val w = measureMcText(mc, letter) * textScale

        rect(cx - half - 0.6f * scale, cy - half - 0.6f * scale, badgeSize + 1.2f * scale, badgeSize + 1.2f * scale, rimColor, (badgeSize + 1.2f * scale) / 2f)
        rect(cx - half, cy - half, badgeSize, badgeSize, bgColor, half)
        mcText(letter, cx - w / 2f + 0.25f * scale, cy - 3.6f * textScale, textColor, shadow = false, scale = textScale)
    }

    private fun projectToEdge(
        cx: Float,
        cy: Float,
        halfExtent: Float,
        cornerRadius: Float,
        circular: Boolean,
        angleRad: Double,
    ): Pair<Float, Float> {
        val dirX = cos(angleRad).toFloat()
        val dirY = sin(angleRad).toFloat()
        if (circular) {
            return (cx + dirX * halfExtent) to (cy + dirY * halfExtent)
        }
        val boxLimit = halfExtent / maxOf(abs(dirX), abs(dirY), 0.001f)
        var px = dirX * boxLimit
        var py = dirY * boxLimit
        val innerR = (cornerRadius - 3f).coerceIn(0f, halfExtent)
        val limit = halfExtent - innerR
        if (abs(px) > limit && abs(py) > limit && innerR > 0.5f) {
            val sx = if (px >= 0f) 1f else -1f
            val sy = if (py >= 0f) 1f else -1f
            val cornerCx = sx * limit
            val cornerCy = sy * limit
            val odx = px - cornerCx
            val ody = py - cornerCy
            val len = sqrt(odx * odx + ody * ody).coerceAtLeast(0.001f)
            px = cornerCx + (odx / len) * innerR
            py = cornerCy + (ody / len) * innerR
        }
        return (cx + px) to (cy + py)
    }

    private fun RenderContext.drawPlayerArrow(cx: Float, cy: Float, angleRad: Double, r: Float) {
        val tipX = cx + (cos(angleRad) * r).toFloat()
        val tipY = cy + (sin(angleRad) * r).toFloat()
        val leftAngle = angleRad + 2.42
        val rightAngle = angleRad - 2.42
        val tailX = cx - (cos(angleRad) * (r * 0.34f)).toFloat()
        val tailY = cy - (sin(angleRad) * (r * 0.34f)).toFloat()
        val lx = cx + (cos(leftAngle) * (r * 0.95f)).toFloat()
        val ly = cy + (sin(leftAngle) * (r * 0.95f)).toFloat()
        val rx = cx + (cos(rightAngle) * (r * 0.95f)).toFloat()
        val ry = cy + (sin(rightAngle) * (r * 0.95f)).toFloat()

        val outlineR = r * 1.24f
        val outTipX = cx + (cos(angleRad) * outlineR).toFloat()
        val outTipY = cy + (sin(angleRad) * outlineR).toFloat()
        val outTailX = cx - (cos(angleRad) * (outlineR * 0.36f)).toFloat()
        val outTailY = cy - (sin(angleRad) * (outlineR * 0.36f)).toFloat()
        val outLx = cx + (cos(leftAngle) * (outlineR * 0.98f)).toFloat()
        val outLy = cy + (sin(leftAngle) * (outlineR * 0.98f)).toFloat()
        val outRx = cx + (cos(rightAngle) * (outlineR * 0.98f)).toFloat()
        val outRy = cy + (sin(rightAngle) * (outlineR * 0.98f)).toFloat()

        val darkPath = PolyPath().apply {
            moveTo(outTipX, outTipY)
            lineTo(outLx, outLy)
            lineTo(outTailX, outTailY)
            lineTo(outRx, outRy)
            close()
        }
        val arrowPath = PolyPath().apply {
            moveTo(tipX, tipY)
            lineTo(lx, ly)
            lineTo(tailX, tailY)
            lineTo(rx, ry)
            close()
        }
        fillPath(darkPath, PolyColor(0xEE040914.toInt()))
        fillPath(arrowPath, PolyColor(0xFFFFFFFF.toInt()))
    }
}
//?}
