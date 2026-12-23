package org.polyfrost.polyplus.client.frost

import kotlinx.serialization.json.Json
import org.polyfrost.polyplus.PolyPlusConstants
import java.io.File

internal object FrostFirebaseConfig {
    const val API_KEY = "AIzaSyDg0bYoCJJpg7rnPHp_TTgHixK6xAJLLGE"
    const val PROJECT_ID = "frost-lancher"
    const val AUTH_BASE = "https://identitytoolkit.googleapis.com/v1"
    const val SECURE_TOKEN_BASE = "https://securetoken.googleapis.com/v1/token"
    const val RTDB_BASE = "https://frost-lancher-default-rtdb.asia-southeast1.firebasedatabase.app"
    const val FIRESTORE_BASE = "https://firestore.googleapis.com/v1/projects/$PROJECT_ID/databases/(default)/documents"

    val JSON = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun dataDir(): File = File(PolyPlusConstants.NAME).apply {
        if (!isDirectory) mkdirs()
    }
}
