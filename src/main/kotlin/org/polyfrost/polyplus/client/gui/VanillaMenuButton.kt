package org.polyfrost.polyplus.client.gui

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import org.polyfrost.compose.backend.PolyCanvas
import org.polyfrost.compose.host.OversampledSvgPainter
import org.polyfrost.compose.minecraft.canvas.InlinePolyCanvas
import org.polyfrost.polyplus.client.PolyPlusMainMenuConfig
import org.polyfrost.polyplus.mixin.client.access.ScreenAccessor
import java.util.WeakHashMap
import kotlin.math.roundToInt

//? if > 1.8.9 {
import androidx.compose.ui.geometry.Offset
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents
import net.fabricmc.fabric.api.event.Event
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.client.gui.screens.options.OptionsScreen
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
//?} else
//import net.minecraft.client.gui.widget.ButtonWidget

object VanillaMenuButton {
    private const val SIZE = 20
    private const val MARGIN = 4
    private const val GAP = 2
    private const val ICON = 12
    private const val FROST_ICON = 16
    private const val SVG_OVERSAMPLE = 2f
    private const val DISABLED_ALPHA = 0.5f
    internal const val FROST_ICON_PATH = "assets/polyplus/mainmenu/frost-icon.png"
    internal const val FROST_FALLBACK_ICON_PATH = "assets/polyplus/mainmenu/logo.svg"

    private val drawScope by lazy { CanvasDrawScope() }
    private val white by lazy { ColorFilter.tint(Color.White) }
    private val frostPaint by lazy { Paint().apply { filterQuality = FilterQuality.High } }
    private var frostIconAttempted = false
    private var cachedFrostIconImage: ImageBitmap? = null
    private var frostFallbackAttempted = false
    private var cachedFrostFallbackPainter: Painter? = null

    private fun frostIconImage(): ImageBitmap? {
        if (!frostIconAttempted) {
            frostIconAttempted = true
            cachedFrostIconImage = MainMenuRasterAssets.loadNow(FROST_ICON_PATH)
        }
        return cachedFrostIconImage
    }

    private fun frostFallbackPainter(): Painter? {
        if (!frostFallbackAttempted) {
            frostFallbackAttempted = true
            cachedFrostFallbackPainter = runCatching {
                VanillaMenuButton::class.java.getResourceAsStream("/$FROST_FALLBACK_ICON_PATH")?.use { stream ->
                    OversampledSvgPainter(stream.readBytes(), SVG_OVERSAMPLE, "polyplus-menu:frost-logo")
                }
            }.getOrNull()
        }
        return cachedFrostFallbackPainter
    }

    private fun drawFrostIcon(canvas: PolyCanvas, screenWidth: Int, btnX: Int, btnY: Int, active: Boolean) {
        if (screenWidth <= 0) return
        val scale = Minecraft.getInstance().window.width / screenWidth.toFloat()
        val alpha = if (active) 1f else DISABLED_ALPHA
        val image = frostIconImage()
        if (image != null) {
            frostPaint.alpha = alpha
            val inset = (SIZE - FROST_ICON) / 2f
            val dstSize = (FROST_ICON * scale).roundToInt().coerceAtLeast(1)
            canvas.drawImageRect(
                image,
                IntOffset.Zero,
                IntSize(image.width, image.height),
                IntOffset(((btnX + inset) * scale).roundToInt(), ((btnY + inset) * scale).roundToInt()),
                IntSize(dstSize, dstSize),
                frostPaint,
            )
            return
        }
        val fallback = frostFallbackPainter() ?: return
        val window = Minecraft.getInstance().window
        val inset = (SIZE - ICON) / 2f
        drawScope.draw(Density(1f), LayoutDirection.Ltr, canvas, Size(window.width.toFloat(), window.height.toFloat())) {
            translate((btnX + inset) * scale, (btnY + inset) * scale) {
                with(fallback) { draw(Size(ICON * scale, ICON * scale), alpha = alpha, colorFilter = white) }
            }
        }
    }

    //? if > 1.8.9 {
    private val LATE_PHASE: Identifier = Identifier.fromNamespaceAndPath("polyplus", "late_screen_widgets")
    private const val BADGE_RADIUS = 2.5f
    private val BADGE_COLOR = Color(0xFFE5484D)
    private val added = WeakHashMap<Screen, Button>()
    private val integrations = WeakHashMap<Screen, List<Pair<ModIntegrationButton, Button>>>()

    fun register() {
        ScreenEvents.AFTER_INIT.addPhaseOrdering(Event.DEFAULT_PHASE, LATE_PHASE)
        ScreenEvents.AFTER_INIT.register(LATE_PHASE) { _, screen, _, _ ->
            val vanillaTitle = screen is TitleScreen && !MainMenuReplacement.replacesTitleScreen()
            if (vanillaTitle || MainMenuReplacement.isMenu(screen)) MenuIntegrations.onMenuInit(screen)
            // AFTER_INIT also fires on resize, and OptionsScreen only re-lays out its widgets there instead of rebuilding them
            added[screen]?.takeIf { it in screen.children() }?.let {
                it.x = screen.width - SIZE - MARGIN
                integrations[screen]?.forEachIndexed { index, (_, entryButton) ->
                    entryButton.x = it.x - (index + 1) * (SIZE + GAP)
                }
                return@register
            }
            val button = when {
                screen is OptionsScreen -> optionsButton(screen.width)
                vanillaTitle -> lobbyButton(screen.width)
                else -> return@register
            }
            (screen as ScreenAccessor).polyplusAddRenderableWidget(button)
            added[screen] = button
            val placed = if (vanillaTitle) addMenuIntegrations(screen, button.x) else emptyList()
            integrations[screen] = placed
            registerIconOverlay(screen, button, placed)
        }
    }

    private fun addMenuIntegrations(screen: Screen, right: Int): List<Pair<ModIntegrationButton, Button>> {
        if (PolyPlusMainMenuConfig.hideMainMenuModButtons) return emptyList()
        return MenuIntegrations.buttons().mapIndexed { index, entry ->
            val button = Button.builder(Component.empty()) { entry.onClick(screen) }
                .tooltip(Tooltip.create(Component.literal(entry.tooltip)))
                .bounds(right - (index + 1) * (SIZE + GAP), MARGIN, SIZE, SIZE)
                .build()
            (screen as ScreenAccessor).polyplusAddRenderableWidget(button)
            entry to button
        }
    }

    private fun registerIconOverlay(screen: Screen, button: Button, placed: List<Pair<ModIntegrationButton, Button>>) {
        //? if >= 26.4 {
        ScreenEvents.afterExtract(screen).register { _, ctx -> InlinePolyCanvas.draw(ctx) { drawAllIcons(it, screen, button, placed) } }
        //?} elif >= 26.1 {
        /*ScreenEvents.afterExtract(screen).register { _, ctx, _, _, _ -> InlinePolyCanvas.draw(ctx) { drawAllIcons(it, screen, button, placed) } }
        *///?} else {
        /*ScreenEvents.afterRender(screen).register { _, ctx, _, _, _ -> InlinePolyCanvas.draw(ctx) { drawAllIcons(it, screen, button, placed) } }
        *///?}
    }

    private fun drawAllIcons(
        canvas: PolyCanvas,
        screen: Screen,
        button: Button,
        placed: List<Pair<ModIntegrationButton, Button>>,
    ) {
        if (screen.width <= 0) return
        //~ if >= 26.4 'button.visible' -> 'button.isVisible'
        if (button.isVisible) {
            drawFrostIcon(canvas, screen.width, button.x, button.y, button.active)
        }
        if (placed.isEmpty()) return
        val window = Minecraft.getInstance().window
        val scale = window.width / screen.width.toFloat()
        drawScope.draw(Density(1f), LayoutDirection.Ltr, canvas, Size(window.width.toFloat(), window.height.toFloat())) {
            for ((entry, integrationButton) in placed) {
                val painter = entry.painter ?: continue
                val inset = (SIZE - ICON) / 2f
                translate((integrationButton.x + inset) * scale, (integrationButton.y + inset) * scale) {
                    with(painter) { draw(Size(ICON * scale, ICON * scale), colorFilter = white) }
                }
                if (entry.badge() > 0) {
                    drawCircle(BADGE_COLOR, BADGE_RADIUS * scale, Offset((integrationButton.x + SIZE - 1) * scale, (integrationButton.y + 1) * scale))
                }
            }
        }
    }

    private fun optionsButton(screenWidth: Int): Button =
        Button.builder(Component.empty()) { PolyPlusOneConfigIntegration.openOneClientSettings() }
            .tooltip(Tooltip.create(Component.translatableWithFallback("polyplus.options.oneclient", "Frost Launcher settings")))
            .bounds(screenWidth - SIZE - MARGIN, MARGIN, SIZE, SIZE)
            .build()

    private fun lobbyButton(screenWidth: Int): Button {
        val unavailable = MainMenuReplacement.lobbyUnavailable()
        val tooltip = if (unavailable) {
            Component.translatable("polyplus.mainmenu.oneClientUnavailable")
        } else {
            Component.translatable("polyplus.mainmenu.switchToOneClient")
        }
        return Button.builder(Component.empty()) { MainMenuReplacement.switchToLobby() }
            .tooltip(Tooltip.create(tooltip))
            .bounds(screenWidth - SIZE - MARGIN, MARGIN, SIZE, SIZE)
            .build()
            .also { it.active = !unavailable }
    }
    //?} else {
    /*const val LEGACY_BUTTON_ID = 0x504C5553

    fun register() {}

    @JvmStatic
    fun legacyButtons(screenWidth: Int): List<ButtonWidget> =
        if (MainMenuReplacement.replacesTitleScreen()) emptyList()
        else listOf(ButtonWidget(LEGACY_BUTTON_ID, screenWidth - SIZE - MARGIN, MARGIN, SIZE, SIZE, "").also { it.active = !MainMenuReplacement.lobbyUnavailable() })

    @JvmStatic
    fun onLegacyButton(id: Int): Boolean {
        if (id != LEGACY_BUTTON_ID) return false
        MainMenuReplacement.switchToLobby()
        return true
    }

    const val LEGACY_OPTIONS_BUTTON_ID = 0x504C5554

    @JvmStatic
    fun legacyOptionsButton(screenWidth: Int): ButtonWidget =
        ButtonWidget(LEGACY_OPTIONS_BUTTON_ID, screenWidth - SIZE - MARGIN, MARGIN, SIZE, SIZE, "")

    @JvmStatic
    fun onLegacyOptionsButton(id: Int): Boolean {
        if (id != LEGACY_OPTIONS_BUTTON_ID) return false
        PolyPlusOneConfigIntegration.openOneClientSettings()
        return true
    }

    @JvmStatic
    fun renderLegacy(screen: Screen) {
        val button = (screen as? ScreenAccessor)?.`polyplus$buttons`()
            ?.firstOrNull { (it.id == LEGACY_OPTIONS_BUTTON_ID || it.id == LEGACY_BUTTON_ID) && it.visible }
            ?: return
        InlinePolyCanvas.draw { canvas ->
            drawFrostIcon(canvas, screen.width, button.x, button.y, button.active)
        }
    }
    *///?}
}
