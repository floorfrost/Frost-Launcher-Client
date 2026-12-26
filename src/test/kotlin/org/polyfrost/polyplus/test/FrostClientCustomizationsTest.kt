package org.polyfrost.polyplus.test

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.polyfrost.oneconfig.api.config.v1.annotations.Keybind
import org.polyfrost.polyplus.client.FrostBranding
import org.polyfrost.polyplus.client.PolyPlusConfig
import org.polyfrost.polyplus.client.PolyPlusControllers
import org.polyfrost.polyplus.client.PolyPlusMainMenuConfig
import org.polyfrost.polyplus.client.PolyPlusPauseConfig
import org.polyfrost.polyplus.client.emotes.EmoteWheelKeybind
import org.polyfrost.polyplus.client.gui.PolyPlusOneConfigIntegration
import org.polyfrost.polyplus.client.gui.VanillaMenuButton
import org.polyfrost.polyplus.client.gui.gamesocial.SocialMenuSize
import org.polyfrost.polyplus.client.gui.lobbyshell.hostWorldAllowed

class FrostClientCustomizationsTest {

    @Test
    fun `requested 13 keybinds are removed while wardrobe keybind stays`() {
        val declaredKeybinds = PolyPlusConfig::class.java.declaredFields
            .mapNotNull { it.getAnnotation(Keybind::class.java)?.title }

        assertEquals(listOf("Open Wardrobe"), declaredKeybinds)

        val removedTitles = listOf(
            "Push to Talk",
            "Push to Mute",
            "Soundboard",
            "Stop Sounds",
            "Socials Menu",
            "Emote Wheel",
            "Stop Emote",
            "Accept Duo Emote",
            "Decline Duo Emote",
            "Toggle Mute",
            "Toggle Deafen",
            "Join/Leave Voice",
            "Ping",
        )
        for (title in removedTitles) {
            assertFalse(title in declaredKeybinds, "Unexpected keybind present: $title")
        }
    }

    @Test
    fun `party oneconfig page and host world toggles are removed`() {
        val pagesField = PolyPlusOneConfigIntegration::class.java.getDeclaredField("oneClientPages")
        pagesField.isAccessible = true
        val pages = pagesField.get(PolyPlusOneConfigIntegration) as List<*>
        assertEquals(5, pages.size)
        val strings = pages.flatMap { page ->
            val cls = page!!.javaClass
            val direct = cls.declaredFields.mapNotNull { f ->
                f.isAccessible = true
                val v = f.get(page)
                when (v) {
                    is String -> v
                    else -> v?.takeIf { it.javaClass.packageName.startsWith("org.polyfrost") }?.javaClass?.declaredFields?.mapNotNull { sf ->
                        if (sf.trySetAccessible()) sf.get(v) as? String else null
                    }?.joinToString("|")
                }
            }
            val methodTitle = listOfNotNull(runCatching { cls.getMethod("title").invoke(page) as? String }.getOrNull())
            direct + methodTitle
        }
        assertEquals(
            listOf(
                "polyplus.json",
                "polyplus-lobby.json",
                "polyplus-mainmenu.json",
                "polyplus-pause.json",
                "polyplus-screens.json",
            ),
            strings,
        )
        assertFalse(strings.any { it.contains("party", ignoreCase = true) })
        assertEquals(SocialMenuSize.MEDIUM, PolyPlusConfig.socialMenuSize)

        assertFalse(PolyPlusMainMenuConfig::class.java.declaredFields.any { it.name == "hideMainMenuHostWorld" })
        assertFalse(PolyPlusPauseConfig::class.java.declaredFields.any { it.name == "replacePauseLanButton" })
    }

    @Test
    fun `host world and removed keybind helpers are disabled`() {
        assertFalse(hostWorldAllowed())
        assertFalse(EmoteWheelKeybind.isBound())
        assertFalse(EmoteWheelKeybind.claimsKey(0, 0))
        assertFalse(EmoteWheelKeybind.claimsButton(0))
        assertFalse(PolyPlusControllers.canBindEmoteWheel())
        assertFalse(PolyPlusConfig.voiceEnabled)
    }

    @Test
    fun `frost branding rewrites OneConfig strings and remaps OneConfig icons`() {
        assertEquals("Welcome to FrostConfig!", FrostBranding.rebrandText("Welcome to OneConfig!"))
        assertEquals(
            "Press 'RSHIFT' to open FrostConfig and access all your mod settings in one place.",
            FrostBranding.rebrandText("Press 'RSHIFT' to open OneConfig and access all your mod settings in one place."),
        )
        assertEquals("Config Keybind", FrostBranding.rebrandText("OneConfig Keybind"))
        assertEquals("Frosted Dark", FrostBranding.rebrandText("Polyfrosted Dark"))
        assertEquals("Glass Light", FrostBranding.rebrandText("PolyGlass Light"))
        assertEquals("FrostConfig", FrostBranding.rebrandText("OneConfig"))
        assertEquals("assets/polyplus/mainmenu/logo.svg", FrostBranding.remapIconPath("/assets/oneconfig/brand/oneconfig-icon.svg"))
        assertEquals("assets/polyplus/brand/oneclient.svg", FrostBranding.remapIconPath("assets/oneconfig/brand/oneconfig.svg"))
        assertEquals("assets/polyplus/brand/frost-wordmark-dark.svg", FrostBranding.remapIconPath("assets/oneconfig/brand/oneconfig-light.svg"))

        assertNotNull(FrostBranding.loadRemappedIcon("assets/oneconfig/brand/oneconfig-icon.svg"))
        val polyplusModIcon = FrostBranding::class.java.classLoader
            .getResourceAsStream("assets/polyplus/modicons/polyplus.svg")
            ?.bufferedReader()
            ?.readText()
        assertNotNull(polyplusModIcon)
        assertTrue(polyplusModIcon!!.contains("viewBox=\"0 0 256 256\""))
        assertFalse(polyplusModIcon.contains("Frame 11"))
    }

    @Test
    fun `vanilla menu and options corner buttons use Frost Launcher assets`() {
        val cl = FrostClientCustomizationsTest::class.java.classLoader
        assertNotNull(cl.getResourceAsStream(VanillaMenuButton.FROST_ICON_PATH), "Missing Frost icon: ${VanillaMenuButton.FROST_ICON_PATH}")
        assertNotNull(cl.getResourceAsStream(VanillaMenuButton.FROST_FALLBACK_ICON_PATH), "Missing Frost SVG fallback: ${VanillaMenuButton.FROST_FALLBACK_ICON_PATH}")
        assertFalse(VanillaMenuButton::class.java.declaredFields.any { it.name.contains("badgeIcon", ignoreCase = true) })
    }
}
