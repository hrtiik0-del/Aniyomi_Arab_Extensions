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

    private val headers = Headers.Builder()
        .add("User-Agent", userAgent)
        .add("Accept-Language", "ar,en-US;q=0.9")
        .build()

    private suspend fun load(url: String, referer: String? = null): Pair<Document, String>? = try {
        val requestHeaders = headers.newBuilder().apply {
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

        val image = selectFirst("img") ?: return null
        val thumbnail = image.attr("abs:data-src")
            .ifBlank { image.attr("abs:data-lazy-src") }
            .ifBlank { image.attr("abs:data-original") }
            .ifBlank { image.attr("abs:src") }
            .ifBlank { image.attr("abs:srcset").substringBefore(" ") }
            .takeIf { it.startsWith("http") }.orEmpty()

        val title = selectFirst("h2,h3,h4,.title,.cartoon-title")?.text()?.trim()
            .orEmpty()
            .ifBlank { image.attr("alt").trim() }
            .ifBlank { attr("title").trim() }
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

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val result = load("$baseUrl/?s=$q&page=$page") ?: return AnimesPage(emptyList(), false)
        val items = result.first.cartoonCards()
        val hasNext = result.first.select("a[rel=next],.next a,a.next").isNotEmpty()
        return AnimesPage(items, hasNext && items.isNotEmpty())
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
            val numbers = Regex("\\d+").findAll(pathPart).mapNotNull { it.value.toFloatOrNull() }.toList()
            val episodeNumber = numbers.lastOrNull() ?: Regex("\\d+").find(label)?.value?.toFloatOrNull() ?: 0f

            SEpisode.create().apply {
                url = href
                name = label
                episode_number = episodeNumber
                date_upload = 0L
            }
        }.distinctBy { it.url }.sortedBy { it.url.substringAfterLast('/').substringBefore('/').toIntOrNull() ?: it.episode_number.toInt() }
    }

    // Kartoney uses one built-in player per episode; expose the episode itself as
    // a single direct playback entry rather than presenting a list of mirrors.
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        listOf(Hoster(hosterUrl = episode.url, hosterName = "تشغيل مباشر"))

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val found = linkedMapOf<String, Pair<String, String>>()
        val visited = mutableSetOf<String>()
        val mediaPattern = Regex(
            """https?:\\?/\\?/[^\\s"'<>]+?\\.(?:m3u8|mp4|webm)(?:\\?[^\\s"'<>]*)?""",
            RegexOption.IGNORE_CASE,
        )

        suspend fun extract(url: String, referer: String, depth: Int) {
            if (depth > 3 || !visited.add(url)) return
            val page = load(url, referer) ?: return
            val doc = page.first
            val finalUrl = page.second

            doc.select("video[src],video source[src],audio source[src],source[src]").forEach { node ->
                val media = node.attr("abs:src").ifBlank { node.attr("abs:data-src") }
                if (media.matches(Regex("(?i)^https?://.+\\.(m3u8|mp4|webm)(\\?.*)?$"))) {
                    found.putIfAbsent(media, finalUrl to node.attr("label").ifBlank { node.attr("res") })
                }
            }

            doc.select("iframe[src],iframe[data-src],video[data-src]").forEach { node ->
                val child = node.attr("abs:src").ifBlank { node.attr("abs:data-src") }
                if (child.startsWith("http") && !child.contains("doubleclick") &&
                    !child.contains("googlesyndication") && !child.contains("googleadservices")) {
                    extract(child, finalUrl, depth + 1)
                }
            }

            val scripts = buildString {
                append(doc.html())
                doc.select("script").forEach { append("\\n").append(it.data()).append(it.html()) }
            }.replace("\\\\/", "/").replace("\\\\u0026", "&").replace("&amp;", "&")

            mediaPattern.findAll(scripts).forEach { match ->
                val media = match.value.replace("\\\\/", "/").replace("\\\\u0026", "&")
                if (media.startsWith("http")) found.putIfAbsent(media, finalUrl to "")
            }

            // Some themes store the player URL in a data attribute or JSON string.
            doc.select("[data-src],[data-video],[data-embed],[data-player],a[href]").forEach { node ->
                val raw = listOf("data-src", "data-video", "data-embed", "data-player", "href")
                    .firstNotNullOfOrNull { key -> node.attr(key).takeIf { it.startsWith("http") } }
                    ?: return@forEach
                if ((raw.contains("embed", true) || raw.contains("player", true)) &&
                    !raw.contains("kartoney.com/watch/")) {
                    extract(raw, finalUrl, depth + 1)
                }
            }
        }

        extract(hoster.hosterUrl, baseUrl, 0)
        return found.map { (url, details) ->
            val label = details.second.ifBlank {
                Regex("(2160|1440|1080|720|480|360)").find(url)?.value?.let { "$itp" }.orEmpty()
            }
            Video(
                videoUrl = url,
                videoTitle = if (label.isBlank()) "Kartoney" else "Kartoney $label",
                resolution = Regex("(2160|1440|1080|720|480|360)").find(url)?.value?.toIntOrNull(),
                headers = headers.newBuilder().set("Referer", details.first).build(),
            )
        }.distinctBy { it.videoUrl }
    }
}
