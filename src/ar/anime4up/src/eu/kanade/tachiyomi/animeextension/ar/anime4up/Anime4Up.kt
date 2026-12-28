package eu.kanade.tachiyomi.animeextension.ar.anime4up

import android.util.Base64

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import extensions.utils.get
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class Anime4Up : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "Anime4Up"
    override val lang = "ar"
    override val baseUrl = "https://animee4up.com"
    override val supportsLatest = true

    private val ua = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"
    private val requestHeaders = Headers.headersOf("User-Agent", ua, "Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
    private val streamRegex = Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)

    private fun absolute(raw: String, from: String = baseUrl): String = runCatching {
        val value = raw.trim().replace("&amp;", "&")
        when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("http://") || value.startsWith("https://") -> value
            else -> from.toHttpUrl().resolve(value)?.toString().orEmpty()
        }
    }.getOrDefault("")

    private suspend fun document(url: String, referer: String? = null): Document? = try {
        val request = requestHeaders.newBuilder().apply {
            referer?.let { set("Referer", it) }
        }.build()
        val response = client.get(url, request)
        Jsoup.parse(response.body.string(), url)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun Element.firstElement(selector: String): Element? {
        val iterator = select(selector).iterator()
        return if (iterator.hasNext()) iterator.next() else null
    }

    private fun Element.toAnime(): SAnime? {
        val href = attr("abs:href").substringBefore("#").trim()
        if (!href.startsWith(baseUrl) || !Regex("/anime/[^/]+/?(?:$|[?#])").containsMatchIn(href)) return null
        if (href.contains("/episode/")) return null

        val imageElement = firstElement("img")
        val image = imageElement?.let {
            it.attr("abs:data-src").ifBlank { it.attr("abs:data-lazy-src") }
                .ifBlank { it.attr("abs:data-original") }.ifBlank { it.attr("abs:src") }
        }.orEmpty()
        val title = attr("title").trim()
            .ifBlank { firstElement("h2,h3,h4,.title,.anime-title,.anime-name")?.text()?.trim().orEmpty() }
            .ifBlank { imageElement?.attr("alt")?.trim().orEmpty() }
            .ifBlank { firstElement("[class*=title]")?.text()?.trim().orEmpty() }
            .ifBlank { text().trim() }
        if (href.isBlank() || title.isBlank()) return null

        return SAnime.create().apply {
            url = href
            this.title = title.replace(Regex("""\s+"""), " ")
            thumbnail_url = image.takeIf { it.startsWith("http") }
        }
    }

    private fun Document.animeCards(): List<SAnime> =
        select("a[href*='/anime/'],.anime-card a[href],.anime__item a[href],.anime-item a[href]")
            .mapNotNull { it.toAnime() }
            .distinctBy { it.url }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        // The site's /anime/ route redirects to the weekly broadcast schedule.
        // Its homepage contains the actual anime cards and pagination.
        val url = if (page <= 1) baseUrl else "$baseUrl/page/$page/"
        val doc = document(url) ?: return AnimesPage(emptyList(), false)
        val items = doc.animeCards()
        val next = doc.firstElement("a[rel=next],.next.page-numbers,a.next") != null
        return AnimesPage(items, next && items.isNotEmpty())
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = if (page == 1) baseUrl else "$baseUrl/page/$page/"
        val doc = document(url) ?: return AnimesPage(emptyList(), false)
        val items = doc.select("a[href*='/anime/']").mapNotNull { it.toAnime() }.distinctBy { it.url }
        val next = doc.firstElement("a[rel=next],.next.page-numbers,a.next") != null
        return AnimesPage(items, next && items.isNotEmpty())
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = document("$baseUrl/?s=$q&paged=$page") ?: return AnimesPage(emptyList(), false)
        val items = doc.animeCards()
        val next = doc.firstElement("a[rel=next],.next.page-numbers,a.next") != null
        return AnimesPage(items, next && items.isNotEmpty())
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = document(anime.url) ?: return anime
        return anime.apply {
            doc.firstElement("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }?.let { title = it }
            val synopsis: String? = doc.firstElement(".synopsis,.story,.description,.anime-story,meta[name=description]")
                ?.let { element -> if (element.tagName() == "meta") element.attr("content") else element.text() }
            description = synopsis
            genre = doc.select("a[href*='/genre/'],a[href*='/category/'],a[href*='/type/']").eachText()
                .distinct().joinToString(", ")
            val poster: String? = doc.firstElement("img[alt*=بوستر],.anime-poster img,.poster img")
                ?.let { element -> element.attr("abs:data-src").ifBlank { element.attr("abs:src") } }
            thumbnail_url = poster?.takeIf { it.startsWith("http") } ?: thumbnail_url
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val doc = document(anime.url) ?: return emptyList()
        return doc.select("a[href*='/episode/']").mapNotNull { a ->
            val href = a.attr("abs:href").ifBlank { return@mapNotNull null }
            val label = a.text().trim().ifBlank { a.firstElement("img")?.attr("alt").orEmpty() }
            val number: Float = Regex("""(?:الحلقة|حلقة|episode|ep)\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
                .find(label)?.groupValues?.get(1)?.toFloatOrNull()
                ?: Regex("""(\d+(?:\.\d+)?)""").find(href.substringBefore("?"))?.groupValues?.get(1)?.toFloatOrNull()
                ?: 0f
            SEpisode.create().apply {
                url = href
                name = label.ifBlank { "الحلقة $number" }
                episode_number = number
                val preview: String? = a.firstElement("img")?.let { element -> element.attr("abs:data-src").ifBlank { element.attr("abs:src") } }
                preview_url = preview
            }
        }.distinctBy { it.url }.sortedBy { it.episode_number }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        listOf(
            Hoster(
                hosterUrl = episode.url,
                hosterName = name,
                memo = buildJsonObject { put("episode", episode.url) },
            ),
        )

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val episodeUrl = hoster.memo["episode"]?.jsonPrimitive?.contentOrNull ?: hoster.hosterUrl
        val doc = document(episodeUrl) ?: return emptyList()
        val found = linkedMapOf<String, Video>()
        val visited = mutableSetOf<String>()

        suspend fun scan(url: String, referer: String, title: String, quality: Int?, depth: Int) {
            if (depth > 3 || !visited.add(url)) return
            if (streamRegex.containsMatchIn(url)) {
                found.putIfAbsent(
                    url,
                    Video(
                        videoUrl = url,
                        videoTitle = title,
                        resolution = quality ?: Regex("""(2160|1440|1080|720|480|360)""")
                            .find(url)?.value?.toIntOrNull(),
                        headers = Headers.headersOf("User-Agent", ua, "Referer", referer),
                    ),
                )
                return
            }

            val page = document(url, referer) ?: return
            val html = page.html().replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
            streamRegex.findAll(html).forEach { match ->
                val media = match.value
                found.putIfAbsent(
                    media,
                    Video(
                        videoUrl = media,
                        videoTitle = title,
                        resolution = quality ?: Regex("""(2160|1440|1080|720|480|360)""")
                            .find(media)?.value?.toIntOrNull(),
                        headers = Headers.headersOf("User-Agent", ua, "Referer", url),
                    ),
                )
            }
            page.select("video[src],video source[src],source[src]").forEach { source ->
                val media = source.attr("abs:src").ifBlank { absolute(source.attr("src"), url) }
                if (streamRegex.containsMatchIn(media)) {
                    found.putIfAbsent(
                        media,
                        Video(
                            videoUrl = media,
                            videoTitle = title,
                            resolution = quality,
                            headers = Headers.headersOf("User-Agent", ua, "Referer", url),
                        ),
                    )
                }
            }
            page.select("iframe[src],iframe[data-src]").forEach { frame ->
                val child = frame.attr("abs:src").ifBlank { absolute(frame.attr("data-src"), url) }
                if (child.startsWith("http")) scan(child, url, title, quality, depth + 1)
            }
        }

        // The host names are shared across episodes, but each episode has its own server URL/ID.
        // Read links from the episode's own server rows instead of hard-coding sample file URLs.
        val serverHosts = listOf(
            "megamax.me", "mega.nz", "mediafire.com", "gofile.io", "uqload",
            "dsvplay.com", "vikingfile.com", "workupload.com", "mp4upload.com", "voe.sx",
        )
        val serverElements = doc.select(
            "[data-link], [data-url], [data-href], [data-embed], [data-src], " +
                "a[href], iframe[src], iframe[data-src], button[onclick], [onclick]",
        )
        val urlPattern = Regex("""https?://[^\\s"'<>]+""", RegexOption.IGNORE_CASE)
        val candidates = linkedMapOf<String, Pair<Element, String>>()

        for (element in serverElements) {
            val rawValues = listOf(
                element.attr("data-link"),
                element.attr("data-url"),
                element.attr("data-href"),
                element.attr("data-embed"),
                element.attr("data-src"),
                element.attr("href"),
                element.attr("src"),
                element.attr("onclick"),
            ).filter { it.isNotBlank() }

            for (rawValue in rawValues) {
                val normalized = rawValue.replace("\\/", "/").replace("&amp;", "&")
                val extracted = urlPattern.findAll(normalized).map { it.value.trimEnd(')', ';', ',') }.toList()
                val values = if (extracted.isNotEmpty()) extracted else listOf(normalized)
                for (value in values) {
                    var link = value.trim().removeSurrounding("'").trim('"', ' ')
                    if (link.isBlank()) continue

                    // Some site builds store an encoded /vid/?id= value in data-link.
                    if (link.contains("/vid/?id=")) {
                        val encoded = link.substringAfter("id=").substringBefore("&")
                        link = runCatching {
                            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
                        }.getOrDefault("")
                    }
                    if (link.startsWith("//")) link = "https:$link"
                    if (!link.startsWith("http")) continue

                    val hostMatches = serverHosts.any { host ->
                        link.contains(host, ignoreCase = true)
                    }
                    val looksLikePlayer = link.contains("embed", true) ||
                        link.contains("player", true) ||
                        element.tagName() == "iframe"
                    if (!hostMatches && !looksLikePlayer && !element.hasAttr("data-link") &&
                        !element.hasAttr("data-embed")
                    ) continue

                    candidates.putIfAbsent(link, element to link)
                }
            }
        }

        for ((link, pair) in candidates) {
            val element = pair.first
            val serverName = element.attr("data-server")
                .ifBlank { element.attr("title") }
                .ifBlank { element.text().trim() }
                .ifBlank {
                    serverHosts.firstOrNull { link.contains(it, ignoreCase = true) } ?: "Server"
                }
            val qualityText = element.attr("data-qu")
                .ifBlank { element.attr("data-quality") }
                .ifBlank { element.text() }
            val quality = Regex("""(2160|1440|1080|720|480|360)""")
                .find(qualityText)?.value?.toIntOrNull()
            val serverTitle = if (quality != null) "$serverName ($quality p)" else serverName
            scan(link, episodeUrl, serverTitle, quality, 0)
        }

        // Fallback for player markup whose URL is nested in a non-standard attribute.
        if (candidates.isEmpty()) {
            val html = doc.html().replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
            for (match in urlPattern.findAll(html)) {
                val link = match.value.trimEnd(')', ';', ',')
                if (serverHosts.any { link.contains(it, ignoreCase = true) }) {
                    val serverName = serverHosts.firstOrNull { link.contains(it, ignoreCase = true) } ?: "Server"
                    scan(link, episodeUrl, serverName, null, 0)
                }
            }
        }

        return found.values.toList()
    }
}
