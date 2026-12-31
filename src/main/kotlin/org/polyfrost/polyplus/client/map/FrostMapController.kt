package org.polyfrost.polyplus.client.map

//? if > 1.8.9 {
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.minecraft.client.Minecraft
import org.polyfrost.oneconfig.api.hud.v1.HudManager
import org.polyfrost.polyplus.PolyPlusConstants
import org.polyfrost.polyplus.client.lobby.LobbyScene
import org.polyfrost.polyplus.client.utils.ClientPlatform

object FrostMapController {
    private const val TOAST_MS = 2600L

    private var initialized = false

    @Volatile
    private var toastText: String? = null

    @Volatile
    private var toastUntilMs: Long = 0L

    fun initialize() {
        if (initialized) return
        initialized = true
        FrostMapConfig.preload()
        HudManager.register(FrostMinimapHud(), PolyPlusConstants.ID, "assets/polyplus/mainmenu/logo.svg")
        ClientTickEvents.END_CLIENT_TICK.register(
            ClientTickEvents.EndTick { mc ->
                if (!FrostMapConfig.enabled) return@EndTick
                FrostWaypointStore.syncWorld(FrostWorldIdentity.current(mc))
                FrostMapTiles.onTick(mc)
            },
        )
        ClientPlayConnectionEvents.DISCONNECT.register { _, _ ->
            FrostMapTiles.clear()
            FrostWaypointStore.syncWorld(null)
        }
        FrostMapBeamRenderer.initialize()
    }

    fun onOpenMapKeybind() {
        if (!FrostMapConfig.enabled) return
        val mc = Minecraft.getInstance()
        if (mc.level == null || mc.player == null || LobbyScene.terrainActive()) return
        drainOffhandChordClicks(mc)
        val current = ClientPlatform.currentScreen()
        if (current is FrostMapScreen) {
            mc.execute { current.dismiss() }
            return
        }
        if (current != null) return
        mc.execute {
            //? if >= 26.2 {
            mc.gui.setScreen(FrostMapScreen(null))
            //?} else {
            /*mc.setScreen(FrostMapScreen(null))
            *///?}
        }
    }

    fun onAddWaypointKeybind() {
        if (!FrostMapConfig.enabled) return
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return
        if (mc.level == null || LobbyScene.terrainActive()) return
        if (ClientPlatform.currentScreen() != null) return
        drainOffhandChordClicks(mc)
        val x = player.blockX
        val y = player.blockY
        val z = player.blockZ
        mc.execute {
            //? if >= 26.2 {
            mc.gui.setScreen(FrostWaypointDialogScreen(null, x, y, z, null))
            //?} else {
            /*mc.setScreen(FrostWaypointDialogScreen(null, x, y, z, null))
            *///?}
        }
    }

    fun onInstantWaypointKeybind() {
        if (!FrostMapConfig.enabled) return
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return
        if (mc.level == null || LobbyScene.terrainActive()) return
        if (ClientPlatform.currentScreen() != null) return
        drainOffhandChordClicks(mc)
        val name = FrostWaypointStore.nextAutoName()
        val saved = FrostWaypointStore.add(
            name = name,
            x = player.blockX,
            y = player.blockY,
            z = player.blockZ,
        ) ?: return
        showToast("Waypoint \"${saved.name}\" set (${saved.x}, ${saved.y}, ${saved.z})")
    }

    fun openFullMapFromUi() {
        val mc = Minecraft.getInstance()
        if (mc.level == null || mc.player == null || LobbyScene.terrainActive()) return
        mc.execute {
            val prev = ClientPlatform.currentScreen()
            //? if >= 26.2 {
            mc.gui.setScreen(FrostMapScreen(prev))
            //?} else {
            /*mc.setScreen(FrostMapScreen(prev))
            *///?}
        }
    }

    fun showToast(message: String) {
        toastText = message
        toastUntilMs = System.currentTimeMillis() + TOAST_MS
    }

    fun activeToast(): Pair<String, Float>? {
        val text = toastText ?: return null
        val left = toastUntilMs - System.currentTimeMillis()
        if (left <= 0L) {
            toastText = null
            return null
        }
        val alpha = (left.toFloat() / 350f).coerceIn(0f, 1f)
        return text to alpha
    }

    private fun drainOffhandChordClicks(mc: Minecraft) {
        while (mc.options.keySwapOffhand.consumeClick()) {
            // Avoid accidental offhand swap when pressing F+G / F+H / F+J
        }
    }
}
//?}
