package org.polyfrost.polyplus.client

/**
 * Rebrands remaining OneConfig / OneUI / Polyfrost UI strings and icon paths to FrostConfig / Frost Launcher.
 */
object FrostBranding {
    private val SKIP_PREFIXES = listOf("http://", "https://", "assets/", "/assets/")
    private val SKIP_SUFFIXES = listOf(".json", ".toml", ".svg", ".png", ".ogg", ".ttf", ".otf")

    private val ICON_REMAPPINGS = mapOf(
        "assets/oneconfig/brand/oneconfig-icon.svg" to "assets/polyplus/mainmenu/logo.svg",
        "assets/oneconfig/brand/oneconfig.svg" to "assets/polyplus/brand/oneclient.svg",
        "assets/oneconfig/brand/oneconfig-white.svg" to "assets/polyplus/brand/oneclient.svg",
        "assets/oneconfig/brand/oneconfig-mc.svg" to "assets/polyplus/brand/oneclient.svg",
        "assets/oneconfig/brand/oneconfig-light.svg" to "assets/polyplus/brand/frost-wordmark-dark.svg",
        "assets/oneconfig/brand/oneconfig-mc-light.svg" to "assets/polyplus/brand/frost-wordmark-dark.svg",
        "assets/oneconfig/brand/by-polyfrost.svg" to "assets/polyplus/brand/oneclient.svg",
    )

    private val TEXT_REPLACEMENTS = listOf(
        "OneConfig Keybind" to "Config Keybind",
        "OneConfig keybind" to "Config keybind",
        "OneConfig" to "FrostConfig",
        "OneUI" to "Frost UI",
        "One UI" to "Frost UI",
        "OneClient" to "Frost Launcher",
        "Polyfrosted" to "Frosted",
        "PolyGlass" to "Glass",
    )

    @JvmStatic
    fun remapIconPath(path: String?): String? {
        if (path.isNullOrEmpty()) return null
        val normalized = path.removePrefix("/")
        return ICON_REMAPPINGS[normalized]
    }

    @JvmStatic
    fun loadRemappedIcon(path: String?): ByteArray? {
        val remapped = remapIconPath(path) ?: return null
        return FrostBranding::class.java.classLoader.getResourceAsStream(remapped)?.use { it.readBytes() }
    }

    @JvmStatic
    fun rebrandText(text: String?): String? {
        if (text.isNullOrEmpty()) return text
        if (!containsLegacyBrand(text)) return text
        if (isProtectedResourceOrUrl(text)) return text
        var result: String = text
        for ((from, to) in TEXT_REPLACEMENTS) {
            if (result.contains(from)) {
                result = result.replace(from, to)
            }
        }
        return result
    }

    @JvmStatic
    fun rebrandKeybindCategory(category: String?): String? {
        if (category.isNullOrBlank()) return category
        var result = rebrandText(category) ?: return category
        if (result == "FrostConfig (FrostConfig)" || result == "Frost Launcher (FrostConfig)") {
            result = result.removeSuffix(" (FrostConfig)") + " (Config)"
        }
        return result
    }

    private fun containsLegacyBrand(text: String): Boolean =
        TEXT_REPLACEMENTS.any { (token, _) -> text.contains(token) }

    private fun isProtectedResourceOrUrl(text: String): Boolean =
        SKIP_PREFIXES.any { text.startsWith(it) } || SKIP_SUFFIXES.any { text.endsWith(it) }
}
