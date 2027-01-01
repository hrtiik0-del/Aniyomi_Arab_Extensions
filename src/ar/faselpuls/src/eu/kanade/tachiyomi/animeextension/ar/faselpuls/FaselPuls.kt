package eu.kanade.tachiyomi.animeextension.ar.faselpuls

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.HttpException
import extensions.utils.Source
import extensions.utils.get
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import kotlin.time.Duration.Companion.seconds

class FaselPuls : Source() {

    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit

    override val name = "FaselPuls"
    override val lang = "ar"
    override val baseUrl = "https://www.faselhd.cc"
    override val supportsLatest = true

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"

    private val requestHeadersBase = Headers.headersOf(
        "User-Agent", userAgent,
        "Accept-Language", "ar,en-US;q=0.9,en;q=0.8",
        "Referer", "$baseUrl/",
    )

    private val playlistRegex = Regex(
        """https?://[^\s"'<>\\]+?\.m3u8(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE,
    )

    private fun resolveUrl(raw: String, pageUrl: String): String? {
        val value = raw.trim().replace("&amp;", "&").replace("\\\\/", "/").trim().removeSurrounding("'").removeSurrounding("\"")
        if (value.isBlank() || value.startsWith("javascript:", true) || value == "#") return null
        return try { pageUrl.toHttpUrl().resolve(value)?.toString() } catch (_: Throwable) { null }
    }

    private suspend fun document(url: String, referer: String? = null): Document? {
        val requestHeaders = requestHeadersBase.newBuilder().apply {
            referer?.let { set("Referer", it) }
        }.build()

        for (attempt in 0..2) {
            try {
                val response = client.get(url.toHttpUrl(), requestHeaders)
                if (response.code == 429) {
                    response.close()
                    if (attempt < 2) {
                        delay(2.seconds * (attempt + 1))
                        continue
                    }
                    return null
                }
                return response.use {
                    if (!it.isSuccessful) return@use null
                    Jsoup.parse(it.body.string(), it.request.url.toString())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpException) {
                if (e.code == 429 && attempt < 2) {
                    delay(2.seconds * (attempt + 1))
                    continue
                }
                return null
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    private fun Element.imageUrl(): String? {
        val image = selectFirst("img") ?: return null
        return image.attr("abs:data-src").ifBlank { image.attr("abs:data-original") }.ifBlank {
            image.attr("abs:src").takeUnless { it.contains("blank", true) }.orEmpty()
        }.let { value -> if (value.startsWith("http")) value else null }
    }

    private fun normalizeEpisodeUrl(url: String): String =
        url.replace(Regex("-\\d+/?$"), "").trimEnd('/')

    private fun cleanSeriesTitle(title: String): String =
        title.replace(Regex("\\s*[-–—]?\\s*الحلقة\\s*\\d+.*$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun Element.toAnime(): SAnime? {
        val supportedPath = Regex(
            """/(episodes|episode|anime-episodes|tvepisodes|movies|movie|asian-movies|foreign-movies|indian-movies|anime|series|asian-series|foreign-series|programs|shows|tvshows)/""",
            RegexOption.IGNORE_CASE,
        )
        val ownLink = if (tagName().equals("a", ignoreCase = true) && hasAttr("href")) this else null
        val candidates = mutableListOf<Element>()
        ownLink?.let(candidates::add)
        candidates.addAll(select("a[href]"))
        val link = candidates.firstOrNull {
            val href = it.attr("abs:href")
            href.startsWith(baseUrl) && supportedPath.containsMatchIn(href)
        } ?: candidates.firstOrNull {
            it.attr("abs:href").startsWith(baseUrl)
        } ?: return null

        val rawUrl = link.attr("abs:href")
        val itemUrl = rawUrl.takeIf { it.startsWith(baseUrl) }?.let(::normalizeEpisodeUrl) ?: return null
        val image = (if (link.tagName().equals("img", ignoreCase = true)) link else link.selectFirst("img"))
            ?: selectFirst("img")
        val rawTitle = selectFirst(".h4, h2, h3, .title")?.text()?.trim()
            .takeUnless { it.isNullOrBlank() }
            ?: link.text().trim().ifBlank { image?.attr("alt")?.trim().orEmpty() }
        if (rawTitle.isBlank()) return null

        return SAnime.create().apply {
            url = itemUrl
            title = cleanSeriesTitle(rawTitle).ifBlank { rawTitle }
            thumbnail_url = image?.let {
                it.attr("abs:data-src").ifBlank { it.attr("abs:data-original") }
                    .ifBlank { it.attr("abs:data-lazy-src") }
                    .ifBlank { it.attr("abs:data-original-src") }
                    .ifBlank { it.attr("abs:src").takeUnless { src -> src.contains("blank", true) }.orEmpty() }
                    .takeIf { src -> src.startsWith("http") }
            }
        }
    }

    private fun Document.cards(): List<SAnime> {
        // Current FaselHD listings also use #postList .col-xl-2 cards.
        val source = select(
            "#postList div.col-xl-2, #postList .col-xl-2, .epDivHome, .epHomeContent, .slideCats, .movieDivHome, .seriesDivHome, .animeDivHome, div.postDiv, article, .item",
        )
        return source.mapNotNull { it.toAnime() }
            .distinctBy { it.url.substringBefore("?").trimEnd('/') }
    }

    private suspend fun browse(path: String, page: Int, pagedFromFirstPage: Boolean = false): AnimesPage {
        val url = when {
            pagedFromFirstPage -> "$baseUrl$path/page/$page"
            page > 1 && path == "/main" -> "$baseUrl/episodes/page/$page"
            page > 1 -> "$baseUrl$path/page/$page"
            else -> baseUrl + path
        }
        val doc = document(url) ?: return AnimesPage(emptyList(), false)
        val items = doc.cards()
        val hasNext = doc.selectFirst(
            "ul.pagination li.active + li a.page-link, a.next, .pagination a[rel=next]",
        ) != null
        return AnimesPage(items, hasNext)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = browse("/main", page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browse("/most_recent", page, pagedFromFirstPage = true)

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isBlank()) return getPopularAnime(page)
        val url = "$baseUrl/?s=$q" + if (page > 1) "&paged=$page" else ""
        val doc = document(url) ?: return AnimesPage(emptyList(), false)
        val items = doc.cards()
        return AnimesPage(items, items.size >= 12)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = document(anime.url) ?: throw Exception("FaselPuls: تعذر تحميل صفحة الحلقة")
        return anime.apply {
            title = cleanSeriesTitle(doc.selectFirst("h1.title, h1")?.text()?.trim().orEmpty()).ifBlank { title }
            description = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
            val posterImage = doc.selectFirst(".posterImg img.poster")
                ?: doc.selectFirst(".posterImg img, img.poster, div.poster img, .poster img")
            val posterRaw: String = if (posterImage == null) {
                doc.selectFirst("meta[property=og:image][content], meta[name=twitter:image][content]")
                    ?.attr("abs:content").orEmpty()
            } else {
                val candidate = posterImage.attr("abs:data-src").ifBlank { posterImage.attr("abs:data-original") }
                    .ifBlank { posterImage.attr("abs:data-lazy-src") }
                    .ifBlank { posterImage.attr("abs:src").let { src -> if (src.contains("blank", true)) "" else src } }
                if (candidate.isNotBlank()) candidate else {
                    doc.selectFirst("meta[property=og:image][content], meta[name=twitter:image][content]")
                        ?.attr("abs:content").orEmpty()
                }
            }
            resolveUrl(posterRaw, anime.url)?.let { thumbnail_url = it }
            status = SAnime.UNKNOWN
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val doc = document(anime.url) ?: return emptyList()
        return doc.select("#epAll a[href], .epAll a[href]")
            .mapNotNull { link ->
                val url = link.attr("abs:href")
                val label = link.text().trim()
                val number = Regex("""(?:الحلقة\s*)?(\d+)""").find(label)
                    ?.groupValues?.get(1)?.toFloatOrNull()
                    ?: Regex("""-(\d+)/?$""").find(url)?.groupValues?.get(1)?.toFloatOrNull()
                    ?: return@mapNotNull null
                SEpisode.create().apply {
                    this.url = url
                    name = label.ifBlank { "الحلقة " + number.toInt() }
                    episode_number = number
                }
            }
            .distinctBy { it.url }
            .sortedBy { it.episode_number }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val doc = document(episode.url) ?: return emptyList()
        val servers = doc.select(".tabs-ul li[onclick], .tabs-ul a[onclick], .tabs-ul [data-src], .tabs-ul [data-url]")
        val hosters = servers.mapIndexedNotNull { index, item ->
            val raw = listOf("onclick", "href", "data-src", "data-url", "src")
                .map { item.attr(it) }.filter { it.isNotBlank() }.joinToString(" ")
                .replace("&amp;", "&").replace("\\\\/", "/")
            val match = Regex("""(?:https?:)?//[^'")\\s]*video_player\\?[^'")\\s]*player_token=[^'")\\s]*|/?[^'")\\s]*video_player\\?[^'")\\s]*player_token=[^'")\\s]*""", RegexOption.IGNORE_CASE)
                .find(raw)?.value ?: return@mapIndexedNotNull null
            val playerUrl = resolveUrl(match, episode.url) ?: return@mapIndexedNotNull null
            Hoster(
                hosterUrl = playerUrl,
                hosterName = item.text().trim().ifBlank { "سيرفر " + (index + 1) },
            )
        }
        return hosters.distinctBy { it.hosterUrl }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val playerDoc = document(hoster.hosterUrl, hoster.hosterUrl.substringBefore("/video_player"))
            ?: return emptyList()
        val html = playerDoc.html().replace("\\\\/", "/").replace("\\\\u0026", "&")
        val rawUrls = playlistRegex.findAll(html).map { it.value }
            .toMutableList()
        playerDoc.select("source[src], video[src], iframe[src], [data-src]")
            .forEach { element ->
                listOf("src", "data-src").forEach { attr ->
                    val value = element.attr(attr)
                    if (value.contains(".m3u8", true) || value.contains(".mp4", true)) rawUrls += value
                }
            }
        val urls = rawUrls.mapNotNull { resolveUrl(it, hoster.hosterUrl) }
            .filter { it.contains(".m3u8", true) || it.contains(".mp4", true) }
            .distinct()

        return urls.map { url ->
            val quality = Regex("""(2160|1440|1080|720|480|360)(?:p)?""", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.get(1)?.toIntOrNull()
            Video(
                videoUrl = url,
                videoTitle = quality?.let { "$it p" } ?: hoster.hosterName,
                resolution = quality,
                headers = requestHeadersBase.newBuilder()
                    .set("Referer", hoster.hosterUrl)
                    .build(),
            )
        }
    }
}
