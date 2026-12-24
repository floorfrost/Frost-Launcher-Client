package org.polyfrost.polyplus.test

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.polyfrost.oneconfig.api.config.v1.annotations.Keybind
import org.polyfrost.polyplus.client.PolyPlusConfig
import org.polyfrost.polyplus.client.PolyPlusControllers
import org.polyfrost.polyplus.client.PolyPlusMainMenuConfig
import org.polyfrost.polyplus.client.PolyPlusPauseConfig
import org.polyfrost.polyplus.client.emotes.EmoteWheelKeybind
import org.polyfrost.polyplus.client.gui.PolyPlusOneConfigIntegration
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
}
