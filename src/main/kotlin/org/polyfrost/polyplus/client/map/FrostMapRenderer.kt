package org.polyfrost.polyplus.client.map

//? if > 1.8.9 {
import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.blockentity.BeaconRenderer
import net.minecraft.world.phys.Vec3
import org.polyfrost.polyplus.client.apollo.ApolloOverlayRenderer
import org.polyfrost.polyplus.client.lobby.LobbyScene
import org.polyfrost.polyplus.client.ping.PingCanvas
import org.polyfrost.polyplus.client.ping.PingGraphics
import org.polyfrost.polyplus.client.ping.PingProjection
import org.polyfrost.polyplus.client.utils.ClientPlatform
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

//? if >= 26.1 {
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents
import net.minecraft.client.renderer.SubmitNodeCollector
//?} elif >= 1.21.10 {
/*import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents
import net.minecraft.client.renderer.SubmitNodeCollector
*///?} else {
/*import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents
import net.minecraft.client.renderer.MultiBufferSource
*///?}

object FrostMapBeamRenderer {
    private const val BEAM_HEIGHT = 1024
    private const val SOLID_RADIUS = 0.2f
    private const val GLOW_RADIUS = 0.25f

    private var initialized = false

    fun initialize() {
        if (initialized) return
        initialized = true
        //? if >= 26.1 {
        LevelRenderEvents.COLLECT_SUBMITS.register { context ->
            submit(context.poseStack(), context.submitNodeCollector())
        }
        //?} elif >= 1.21.10 {
        /*WorldRenderEvents.BEFORE_ENTITIES.register { context ->
            submit(context.matrices(), context.commandQueue())
        }
        *///?} else {
        /*WorldRenderEvents.AFTER_ENTITIES.register { context ->
            val pose = context.matrixStack() ?: return@register
            val buffers = context.consumers() ?: return@register
            renderLegacy(pose, buffers)
        }
        *///?}
    }

    //? if >= 1.21.10 {
    private fun submit(pose: PoseStack, collector: SubmitNodeCollector) {
        if (!FrostMapConfig.enabled || !FrostMapConfig.showWorldBeams) return
        val mc = Minecraft.getInstance()
        val level = mc.level ?: return
        if (LobbyScene.terrainActive() || ApolloOverlayRenderer.hudHidden(mc)) return

        val waypoints = FrostWaypointStore.visibleInCurrentDimension()
        if (waypoints.isEmpty()) return

        val cameraPos = cameraPosition(mc)
        val partialTick = mc.deltaTracker.getGameTimeDeltaPartialTick(true)
        val animation = Math.floorMod(level.gameTime, 40).toFloat() + partialTick
        val renderRange = minOf(mc.options.renderDistance().get() * 16.0, FrostMapConfig.maxBeamDistance.toDouble())

        for (wp in waypoints) {
            if (!wp.beam) continue
            val dx = (wp.x + 0.5) - cameraPos.x
            val dz = (wp.z + 0.5) - cameraPos.z
            if (abs(dx) > renderRange || abs(dz) > renderRange) continue
            val argb = (wp.colorRgb and 0xFFFFFF) or (0xFF shl 24)
            pose.pushPose()
            pose.translate(dx, wp.y - cameraPos.y, dz)
            BeaconRenderer.submitBeaconBeam(
                pose,
                collector,
                BeaconRenderer.BEAM_LOCATION,
                1f,
                animation,
                0,
                BEAM_HEIGHT,
                argb,
                SOLID_RADIUS,
                GLOW_RADIUS,
            )
            pose.popPose()
        }
    }
    //?} else {
    /*private fun renderLegacy(pose: PoseStack, buffers: MultiBufferSource) {
        if (!FrostMapConfig.enabled || !FrostMapConfig.showWorldBeams) return
        val mc = Minecraft.getInstance()
        val level = mc.level ?: return
        if (LobbyScene.terrainActive() || ApolloOverlayRenderer.hudHidden(mc)) return

        val waypoints = FrostWaypointStore.visibleInCurrentDimension()
        if (waypoints.isEmpty()) return

        val cameraPos = cameraPosition(mc)
        //? if >= 1.21.4 {
        val partialTick = mc.deltaTracker.getGameTimeDeltaPartialTick(true)
        //?} else {
        /^val partialTick = mc.timer.getGameTimeDeltaPartialTick(true)
        ^///?}
        val renderRange = minOf(mc.options.renderDistance().get() * 16.0, FrostMapConfig.maxBeamDistance.toDouble())

        for (wp in waypoints) {
            if (!wp.beam) continue
            val dx = (wp.x + 0.5) - cameraPos.x
            val dz = (wp.z + 0.5) - cameraPos.z
            if (abs(dx) > renderRange || abs(dz) > renderRange) continue
            val argb = (wp.colorRgb and 0xFFFFFF) or (0xFF shl 24)
            pose.pushPose()
            pose.translate(dx, wp.y - cameraPos.y, dz)
            BeaconRenderer.renderBeaconBeam(
                pose,
                buffers,
                BeaconRenderer.BEAM_LOCATION,
                partialTick,
                1f,
                level.gameTime,
                0,
                BEAM_HEIGHT,
                argb,
                SOLID_RADIUS,
                GLOW_RADIUS,
            )
            pose.popPose()
        }
    }
    *///?}

    private fun cameraPosition(mc: Minecraft): Vec3 {
        //? if >= 26.2 {
        val camera = mc.gameRenderer.mainCamera()
        //?} else {
        /*val camera = mc.gameRenderer.mainCamera
        *///?}
        //? if >= 1.21.11 {
        return camera.position()
        //?} else {
        /*return camera.getPosition()
        *///?}
    }
}

object FrostMapOverlayRenderer {
    fun render(graphics: PingGraphics?, partialTick: Float) {
        if (!FrostMapConfig.enabled) return
        val mc = Minecraft.getInstance()
        val level = mc.level ?: return
        val player = mc.player ?: return
        if (LobbyScene.terrainActive() || ApolloOverlayRenderer.hudHidden(mc)) return

        val canvas = PingCanvas(graphics)
        renderToast(canvas)

        if (!FrostMapConfig.showWorldPins || ClientPlatform.currentScreen() != null) return
        val waypoints = FrostWaypointStore.visibleInCurrentDimension()
        if (waypoints.isEmpty()) return

        val maxDist = FrostMapConfig.maxBeamDistance.toDouble().coerceAtLeast(64.0)
        for (wp in waypoints) {
            val wx = wp.x + 0.5
            val wy = wp.y + 1.5
            val wz = wp.z + 0.5
            val dx = wx - player.x
            val dy = wy - player.y
            val dz = wz - player.z
            val dist = sqrt(dx * dx + dy * dy + dz * dz)
            if (dist > maxDist) continue

            val point = PingProjection.project(wx, wy, wz, partialTick) ?: continue
            if (!point.onScreen) continue

            val cx = point.x.roundToInt()
            val cy = point.y.roundToInt()
            val rgb = wp.colorRgb and 0xFFFFFF
            val argb = rgb or (0xFF shl 24)
            val label = "${wp.name} (${dist.roundToInt()}m)"
            val labelW = canvas.width(label)

            drawWorldWaypointGlyph(canvas, cx, cy - 8, wp.icon, argb)
            val boxLeft = cx - labelW / 2 - 3
            val boxTop = cy - 1
            canvas.fill(boxLeft, boxTop, boxLeft + labelW + 6, boxTop + 11, 0x99050B16.toInt())
            canvas.fill(boxLeft, boxTop, boxLeft + labelW + 6, boxTop + 1, (0xAA shl 24) or rgb)
            canvas.text(label, cx - labelW / 2, boxTop + 2, 0xFFF0F9FF.toInt(), shadow = true)
        }
        // Keep level referenced for clarity across versions
        level.dimension()
    }

    private fun drawWorldWaypointGlyph(
        canvas: PingCanvas,
        cx: Int,
        cy: Int,
        iconId: String,
        argb: Int,
    ) {
        val rects = FrostWaypointIcons.glyphRects(iconId)
        val left = cx - FrostWaypointIcons.PADDED_GRID / 2
        val top = cy - FrostWaypointIcons.PADDED_GRID / 2
        val ink = 0xEE040914.toInt()
        var i = 0
        while (i < rects.ink.size) {
            canvas.fill(left + rects.ink[i], top + rects.ink[i + 1], left + rects.ink[i + 2], top + rects.ink[i + 3], ink)
            i += 4
        }
        i = 0
        while (i < rects.fill.size) {
            canvas.fill(left + rects.fill[i], top + rects.fill[i + 1], left + rects.fill[i + 2], top + rects.fill[i + 3], argb)
            i += 4
        }
    }

    private fun renderToast(canvas: PingCanvas) {
        val (text, alpha) = FrostMapController.activeToast() ?: return
        val a = (alpha * 255).roundToInt().coerceIn(8, 255)
        val cx = (PingProjection.guiWidth() / 2f).roundToInt()
        val w = canvas.width(text) + 18
        val x = cx - w / 2
        val y = 16
        val bg = ((a * 0.85f).roundToInt() shl 24) or 0x091426
        val accent = (a shl 24) or 0x38BDF8
        val fg = (a shl 24) or 0xE0F2FE
        canvas.fill(x, y, x + w, y + 18, bg)
        canvas.fill(x, y, x + 3, y + 18, accent)
        canvas.text(text, x + 9, y + 5, fg, shadow = true)
    }
}
//?}
