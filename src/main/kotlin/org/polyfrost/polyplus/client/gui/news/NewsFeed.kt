package org.polyfrost.polyplus.client.gui.news

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.apache.logging.log4j.LogManager
import org.polyfrost.polyplus.client.PolyPlusClient
import org.polyfrost.polyplus.client.PolyPlusMainMenuConfig
import org.polyfrost.polyplus.client.utils.ClientPlatform
import org.polyfrost.polyplus.libs.ktor.client.request.get
import org.polyfrost.polyplus.libs.ktor.client.statement.bodyAsText
import org.polyfrost.polyplus.libs.ktor.http.isSuccess
import org.polyfrost.polyplus.privacy.PrivacyConsent
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

internal class NewsPost(
    val title: String,
    val summary: String,
    val link: String,
    val published: Long,
    val image: String?,
)

@Serializable
private data class MojangNewsResponse(val entries: List<MojangNewsEntry> = emptyList())

@Serializable
private data class MojangNewsImage(val url: String = "")

@Serializable
private data class MojangNewsEntry(
    val title: String = "",
    val category: String = "",
    val date: String = "",
    val text: String = "",
    val newsType: List<String> = emptyList(),
    val readMoreLink: String = "",
    val newsPageImage: MojangNewsImage? = null,
    val playPageImage: MojangNewsImage? = null,
)

internal object NewsFeed {
    const val BLOG_URL = "https://www.minecraft.net/en-us/articles"
    private const val FEED_URL = "https://launchercontent.mojang.com/v2/news.json"
    private const val ASSET_BASE = "https://launchercontent.mojang.com"
    private const val REFRESH_MS = 30 * 60 * 1000L
    private const val MAX_POSTS = 30

    private val LOGGER = LogManager.getLogger()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    var posts by mutableStateOf<List<NewsPost>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var loaded by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    private var seen by mutableStateOf(PolyPlusMainMenuConfig.lastSeenNewsMillis)

    private var fetchedAt = 0L
    private var job: Job? = null

    val enabled: Boolean
        get() = PrivacyConsent.allowsOnlineServices()

    val unread: Boolean
        get() = enabled && (posts.firstOrNull()?.published ?: 0L) > seen

    fun refresh(force: Boolean = false) {
        if (!enabled) return
        if (job?.isActive == true) return
        if (!force && loaded && !failed && System.currentTimeMillis() - fetchedAt < REFRESH_MS) return
        loading = true
        job = PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            val result = runCatching {
                val response = PolyPlusClient.HTTP.get(FEED_URL)
                check(response.status.isSuccess()) { "Minecraft news feed returned ${response.status}" }
                parse(response.bodyAsText())
            }
            result.exceptionOrNull()?.let { LOGGER.warn("Failed to load Minecraft news", it) }
            ClientPlatform.runOnMain {
                result.getOrNull()?.let {
                    posts = it
                    fetchedAt = System.currentTimeMillis()
                }
                failed = result.isFailure
                loading = false
                loaded = true
            }
        }
    }

    fun markSeen() {
        val newest = posts.firstOrNull()?.published ?: return
        if (newest <= seen) return
        seen = newest
        PolyPlusMainMenuConfig.lastSeenNewsMillis = newest
        PolyPlusMainMenuConfig.save()
    }

    fun open(post: NewsPost) = ClientPlatform.openUri(post.link)

    fun openBlog() = ClientPlatform.openUri(BLOG_URL)

    internal fun parse(raw: String): List<NewsPost> {
        val decoded = json.decodeFromString(MojangNewsResponse.serializer(), raw)
        val javaEntries = decoded.entries.filter { entry ->
            entry.newsType.any { it.equals("Java", ignoreCase = true) }
        }.ifEmpty { decoded.entries }
        val assetBase = URI(ASSET_BASE)
        val articleBase = URI("https://www.minecraft.net")
        return javaEntries
            .mapNotNull { entry -> toPost(entry, articleBase, assetBase) }
            .distinctBy { it.link }
            .sortedByDescending { it.published }
            .take(MAX_POSTS)
    }

    private fun toPost(entry: MojangNewsEntry, articleBase: URI, assetBase: URI): NewsPost? {
        val title = entry.title.trim().takeIf { it.isNotEmpty() } ?: return null
        val link = web(articleBase, entry.readMoreLink) ?: BLOG_URL
        val published = parseDate(entry.date)
        val rawSummary = entry.text.replace(SPACE, " ").trim()
        val summary = if (entry.category.isNotBlank() && rawSummary.isNotBlank()) {
            "${entry.category.trim()} — $rawSummary"
        } else {
            rawSummary
        }
        val imagePath = entry.newsPageImage?.url?.takeIf { it.isNotBlank() }
            ?: entry.playPageImage?.url?.takeIf { it.isNotBlank() }
        val image = imagePath?.let { web(assetBase, it) }
        return NewsPost(title = title, summary = summary, link = link, published = published, image = image)
    }

    private fun parseDate(raw: String): Long {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0L
        return runCatching {
            LocalDate.parse(trimmed.take(10)).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }.getOrElse {
            runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrDefault(0L)
        }
    }

    private fun web(base: URI, value: String): String? = value.trim().takeIf { it.isNotEmpty() }?.let { trimmed ->
        runCatching { base.resolve(trimmed).takeIf { it.scheme == "https" }?.toString() }.getOrNull()
    }

    private val SPACE = Regex("\\s+")
}
