package org.polyfrost.polyplus.client.legal

import org.polyfrost.polyplus.libs.ktor.client.HttpClient
import org.polyfrost.polyplus.libs.ktor.client.engine.cio.CIO
import org.polyfrost.polyplus.libs.ktor.client.plugins.HttpTimeout
import org.polyfrost.polyplus.libs.ktor.client.plugins.defaultRequest
import org.polyfrost.polyplus.libs.ktor.client.request.get
import org.polyfrost.polyplus.libs.ktor.client.statement.bodyAsText
import org.polyfrost.polyplus.libs.ktor.http.userAgent
import net.fabricmc.loader.api.FabricLoader
import org.apache.logging.log4j.LogManager
import org.polyfrost.polyplus.PolyPlusConstants
import org.polyfrost.polyplus.client.PolyPlusClient
import java.io.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.polyfrost.polyplus.client.utils.runSuspendCatching
import org.polyfrost.polyplus.privacy.PrivacyConsent

@Serializable
data class LegalDocument(
    val version: Int = 1,
    @SerialName("privacy_version") val privacyVersion: Int? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    val terms: String = "",
    val privacy: String? = null,
    @SerialName("terms_url") val termsUrl: String? = null,
    @SerialName("privacy_url") val privacyUrl: String? = null,
) {
    val resolvedPrivacyVersion: Int get() = privacyVersion ?: version
    val resolvedTermsUrl: String get() = termsUrl?.takeIf { it.isNotBlank() } ?: LegalDocuments.TERMS_URL
    val resolvedPrivacyUrl: String get() = privacyUrl?.takeIf { it.isNotBlank() } ?: LegalDocuments.PRIVACY_URL
    val privacyBody: String? get() = privacy?.takeIf { it.isNotBlank() }
}

object LegalDocuments {
    const val TERMS_URL = "https://github.com/floorfrost/Frost-Launcher-Client"
    const val PRIVACY_URL = "https://github.com/floorfrost/Frost-Launcher-Client"

    private const val DOCUMENT_URL = "https://github.com/floorfrost/Frost-Launcher-Client"

    private val LOGGER = LogManager.getLogger("PolyPlus/Legal")

    private val client by lazy {
        HttpClient(CIO) {
            defaultRequest { userAgent("${PolyPlusConstants.NAME}/${PolyPlusConstants.VERSION}") }
            install(HttpTimeout) {
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 20_000
            }
        }
    }

    private val cacheFile: File
        get() = File(FabricLoader.getInstance().gameDir.toFile(), "polyplus/terms.json")

    suspend fun load(): Result<LegalDocument> = Result.success(
        LegalDocument(
            version = 1,
            privacyVersion = 1,
            terms = "Frost Launcher Client connects to Mojang news and Frost Launcher Firebase services when online features are enabled.",
            termsUrl = TERMS_URL,
            privacyUrl = PRIVACY_URL,
        ),
    )

    private fun cache(body: String) {
        runCatching {
            val target = cacheFile
            target.parentFile?.mkdirs()
            target.writeText(body)
        }.onFailure { LOGGER.warn("Could not cache the Terms of Service document", it) }
    }

    private fun cached(): LegalDocument? = runCatching {
        cacheFile.takeIf { it.isFile }?.readText()?.let {
            PolyPlusClient.JSON.decodeFromString(LegalDocument.serializer(), it)
        }
    }.getOrNull()
}
