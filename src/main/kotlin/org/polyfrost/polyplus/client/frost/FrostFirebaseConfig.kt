package org.polyfrost.polyplus.client.frost

import kotlinx.serialization.json.Json
import net.fabricmc.loader.api.FabricLoader
import org.polyfrost.polyplus.PolyPlusConstants
import java.io.File
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal object FrostFirebaseConfig {
    const val API_KEY = "AIzaSyDg0bYoCJJpg7rnPHp_TTgHixK6xAJLLGE"
    const val PROJECT_ID = "frost-lancher"
    const val AUTH_BASE = "https://identitytoolkit.googleapis.com/v1"
    const val SECURE_TOKEN_BASE = "https://securetoken.googleapis.com/v1/token"
    const val CLOUDFLARE_API_BASE = "https://frost-launcher-api.frost-launcher-cloudflare-worker.workers.dev"
    const val RTDB_BASE = "https://frost-lancher-default-rtdb.asia-southeast1.firebasedatabase.app"
    const val FIRESTORE_BASE = "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents"

    fun apiBase(): String {
        val raw = (System.getProperty("frost.apiBase") ?: System.getenv("FROST_API_BASE"))?.trim()
        return if (!raw.isNullOrBlank()) raw.trimEnd('/') else CLOUDFLARE_API_BASE
    }

    fun urlEncode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    val JSON = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun dataDir(): File {
        val base = runCatching { FabricLoader.getInstance().gameDir.toFile() }.getOrElse { File(".") }
        return File(base, PolyPlusConstants.NAME).apply {
            if (!isDirectory) mkdirs()
        }
    }
}
