package eu.kanade.tachiyomi.animeextension.ar.kartoney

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
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class Kartoney : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "Kartoney"
    override val lang = "ar"
    override val baseUrl = "https://kartoney.com"
    override val supportsLatest = true

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val defaultHeaders = Headers.Builder()
        .add("User-Agent", userAgent)
        .add("Accept-Language", "ar,en-US;q=0.9")
        .build()

    private suspend fun load(url: String, referer: String? = null): Pair<Document, String>? = try {
        val requestHeaders = defaultHeaders.newBuilder().apply {
            referer?.let { set("Referer", it) }
        }.build()
        val response = client.get(url.toHttpUrl(), requestHeaders, ensureSuccess = false)
        if (!response.isSuccessful) {
            response.close()
            null
        } else {
            response.use {
                val finalUrl = it.request.url.toString()
                Jsoup.parse(it.body.string(), finalUrl) to finalUrl
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun Element.toCartoon(): SAnime? {
        val href = attr("abs:href").substringBefore("#")
        if (!href.startsWith(baseUrl) || !href.substringAfter(baseUrl).substringBefore("?")
                .trimEnd('/').matches(Regex("^/cartoon/[^/]+$"))) return null

        val image = selectFirst("img")
        val thumbnail = image?.attr("abs:data-src").orEmpty()
            .ifBlank { image?.attr("abs:data-lazy-src").orEmpty() }
            .ifBlank { image?.attr("abs:data-original").orEmpty() }
            .ifBlank { image?.attr("abs:src").orEmpty() }
            .ifBlank { image?.attr("abs:srcset")?.substringBefore(" ").orEmpty() }
            .takeIf { it.startsWith("http") }.orEmpty()

        val title = selectFirst("h1,h2,h3,h4,.title,.cartoon-title,.card-title")?.text()?.trim()
            .orEmpty()
            .ifBlank { image?.attr("alt").orEmpty().trim() }
            .ifBlank { attr("title").trim() }
            .ifBlank { text().trim() }
        if (title.isBlank()) return null

        return SAnime.create().apply {
            url = href
            this.title = title
            thumbnail_url = thumbnail
        }
    }

    private fun Document.cartoonCards(): List<SAnime> =
        select("a[href*='/cartoon/']").mapNotNull { it.toCartoon() }.distinctBy { it.url }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val url = if (page == 1) "$baseUrl/" else "$baseUrl/library/?page=$page"
        val result = load(url) ?: return AnimesPage(emptyList(), false)
        val items = result.first.cartoonCards()
        val hasNext = result.first.select("a[rel=next],.next a,a.next").isNotEmpty() ||
            result.first.select("a[href]").any { it.text().contains("التالي") }
        return AnimesPage(items, hasNext && items.isNotEmpty())
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val result = load("$baseUrl/library/?page=$page") ?: return AnimesPage(emptyList(), false)
        val items = result.first.cartoonCards()
        val hasNext = result.first.select("a[rel=next],.next a,a.next").isNotEmpty() ||
            result.first.select("a[href]").any { it.text().contains("التالي") }
        return AnimesPage(items, hasNext && items.isNotEmpty())
    }

    private fun normalizeSearch(value: String): String =
        value.lowercase()
            .replace(Regex("[\\u064B-\\u065F\\u0670\\u0640]"), "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ى', 'ي')
            .replace(Regex("\\s+"), " ")
            .trim()

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank() || page > 1) return AnimesPage(emptyList(), false)

        // The current Kartoney library page indexes the complete catalogue.
        // Search it locally instead of relying on an unverified WordPress-style ?s= route.
        val library = load("$baseUrl/library/")
        val allItems = library?.first?.cartoonCards().orEmpty()
        val needle = normalizeSearch(query)
        val matches = allItems.filter { normalizeSearch(it.title).contains(needle) }

        if (matches.isNotEmpty()) return AnimesPage(matches, false)

        // Fallback for any titles omitted from the public library index.
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val fallback = load("$baseUrl/?s=$q")
            ?: return AnimesPage(emptyList(), false)
        val fallbackItems = fallback.first.cartoonCards()
            .filter { normalizeSearch(it.title).contains(needle) }
        return AnimesPage(fallbackItems, false)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = load(anime.url)?.first ?: return anime
        val title = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        val description = doc.selectFirst(
            "meta[name=description],meta[property=og:description]"
        )?.attr("content")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst(".description,.synopsis,.cartoon-description,article p")?.text()

        return anime.apply {
            if (title.isNotBlank()) this.title = title
            if (!description.isNullOrBlank()) this.description = description
            genre = doc.select("a[href*='/genre/'],a[href*='/category/'],.genres a")
                .eachText().distinct().joinToString(", ")
            thumbnail_url = doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?.takeIf { it.startsWith("http") } ?: thumbnail_url
            status = SAnime.UNKNOWN
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val doc = load(anime.url)?.first ?: return emptyList()
        return doc.select("a[href*='/watch/']").mapNotNull { element ->
            val href = element.attr("abs:href").substringBefore("#")
            if (!href.startsWith("$baseUrl/watch/")) return@mapNotNull null
            val label = element.text().trim().ifBlank {
                element.selectFirst("img")?.attr("alt")?.trim().orEmpty()
            }.ifBlank { "حلقة" }

            val pathPart = href.trimEnd('/').substringAfterLast('/')
            val episodeNumber = Regex("(\\d+)-(\\d+)").find(pathPart)?.groupValues?.get(2)?.toFloatOrNull()
                ?: Regex("\\d+").find(label)?.value?.toFloatOrNull() ?: 0f

            SEpisode.create().apply {
                url = href
                name = label
                episode_number = episodeNumber
            }
        }.distinctBy { it.url }.sortedBy { it.url.substringAfterLast('/').substringBefore('/').toIntOrNull() ?: it.episode_number.toInt() }
    }

    // Kartoney uses one built-in player per episode; expose the episode itself as
    // a single direct playback entry rather than presenting a list of mirrors.
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        listOf(Hoster(hosterUrl = episode.url, hosterName = "تشغيل مباشر"))

    private fun resolvePlayerUrl(rawValue: String, pageUrl: String): String {
        val raw = rawValue.trim()
            .removeSurrounding("\"", "\"")
            .removeSurrounding("'", "'")
            .replace("&amp;", "&")
            .replace("\\\\/", "/")
            .replace("\\\\u0026", "&")
        if (raw.isBlank() || raw.startsWith("javascript:", true) ||
            raw.startsWith("data:", true) || raw.startsWith("blob:", true)) return ""
        return runCatching {
            val base = pageUrl.toHttpUrl()
            when {
                raw.startsWith("//") -> "https:$raw"
                raw.startsWith("http://") || raw.startsWith("https://") -> raw
                else -> base.resolve(raw)?.toString().orEmpty()
            }
        }.getOrDefault("")
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val found = linkedMapOf<String, String>()
        val visited = mutableSetOf<String>()
        val mediaPattern = Regex(
            """(?:(?:https?:)?//)[^\s"'<>\\]+?\.(?:m3u8|mp4|webm)(?:\?[^\s"'<>\\]*)?""",
            RegexOption.IGNORE_CASE,
        )
        val mediaExtension = Regex("""(?i)\.(m3u8|mp4|webm)(?:\?.*)?$""")

        suspend fun collect(rawUrl: String, referer: String, depth: Int) {
            if (depth > 4) return
            val url = resolvePlayerUrl(rawUrl, referer)
            if (url.isBlank()) return

            if (mediaExtension.containsMatchIn(url)) {
                found.putIfAbsent(url, referer)
                return
            }
            if (!visited.add(url)) return

            val page = load(url, referer) ?: return
            val doc = page.first
            val finalUrl = page.second

            // Read native HTML5 media elements and lazy-loaded source attributes.
            val mediaSelectors = "video, audio, source, video source, audio source"
            for (node in doc.select(mediaSelectors)) {
                val values = listOf(
                    "src", "data-src", "data-hls", "data-file", "data-video",
                    "data-url", "data-lazy-src",
                )
                for (key in values) {
                    val raw = node.attr(key).trim()
                    if (raw.isBlank()) continue
                    val resolved = resolvePlayerUrl(raw, finalUrl)
                    if (resolved.isBlank()) continue
                    if (mediaExtension.containsMatchIn(resolved)) {
                        found.putIfAbsent(resolved, finalUrl)
                    } else if (key != "src" && depth < 4) {
                        collect(resolved, finalUrl, depth + 1)
                    }
                }
            }

            // Follow embedded player frames and common lazy-player attributes.
            val playerSelectors =
                "iframe[src], iframe[data-src], [data-embed], [data-embed-url], " +
                "[data-player], [data-player-url], [data-video], [data-file], " +
                "[data-hls], [data-url]"
            for (node in doc.select(playerSelectors)) {
                val values = listOf(
                    "src", "data-src", "data-embed", "data-embed-url", "data-player",
                    "data-player-url", "data-video", "data-file", "data-hls",
                    "data-url", "data-lazy-src", "data-config", "data-setup", "onclick",
                )
                for (key in values) {
                    val raw = node.attr(key).trim()
                    if (raw.isBlank()) continue
                    val candidates = mutableListOf<String>()
                    if (key in listOf("src", "data-src", "data-embed", "data-embed-url",
                            "data-player", "data-player-url", "data-video", "data-file",
                            "data-hls", "data-url", "data-lazy-src")) {
                        candidates += raw
                    }
                    val normalized = raw.replace("\\\\/", "/")
                        .replace("\\\\u0026", "&").replace("&amp;", "&")
                    mediaPattern.findAll(normalized).forEach { candidates += it.value }
                    for (candidate in candidates.distinct()) {
                        val resolved = resolvePlayerUrl(candidate, finalUrl)
                        if (resolved.isBlank()) continue
                        if (mediaExtension.containsMatchIn(resolved)) {
                            found.putIfAbsent(resolved, finalUrl)
                        } else if (depth < 4 &&
                            !resolved.contains("doubleclick", true) &&
                            !resolved.contains("googlesyndication", true) &&
                            !resolved.contains("googleadservices", true)) {
                            collect(resolved, finalUrl, depth + 1)
                        }
                    }
                }
            }

            // Some players keep their source in inline JavaScript or JSON.
            val scripts = buildString {
                append(doc.html())
                doc.select("script").forEach {
                    append("\\n").append(it.data()).append(it.html())
                }
            }.replace("\\\\/", "/")
                .replace("\\\\u0026", "&")
                .replace("&amp;", "&")
                .replace("\\u003A", ":")
                .replace("\\u002F", "/")

            mediaPattern.findAll(scripts).forEach { match ->
                val resolved = resolvePlayerUrl(match.value, finalUrl)
                if (resolved.isNotBlank() && mediaExtension.containsMatchIn(resolved)) {
                    found.putIfAbsent(resolved, finalUrl)
                }
            }
        }

        collect(hoster.hosterUrl, baseUrl, 0)

        return found.map { (mediaUrl, referer) ->
            val resolution = Regex("""(2160|1440|1080|720|480|360)""")
                .find(mediaUrl)?.value?.toIntOrNull()
            Video(
                videoUrl = mediaUrl,
                videoTitle = if (resolution == null) "Kartoney" else "Kartoney $resolution",
                resolution = resolution,
                headers = defaultHeaders.newBuilder().set("Referer", referer).build(),
            )
        }.distinctBy { it.videoUrl }
    }
}
