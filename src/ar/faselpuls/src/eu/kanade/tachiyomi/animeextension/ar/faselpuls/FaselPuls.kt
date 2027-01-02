package eu.kanade.tachiyomi.animeextension.ar.faselpuls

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
import kotlinx.coroutines.delay
import okhttp3.CacheControl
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
    override val baseUrl = "https://web1212x.faselhdx.life"
    override val supportsLatest = true

    override fun headersBuilder(): Headers.Builder =
        super.headersBuilder().add("Referer", "$baseUrl/")

    private fun requestHeaders(referer: String? = null): Headers =
        headers.newBuilder()
            .set("Referer", referer ?: "$baseUrl/")
            .set("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
            .build()

    private val playlistRegex = Regex(
        """(?:https?:)?//[^\s"'<>\\]+?\.m3u8(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE,
    )

    private fun resolveUrl(raw: String, pageUrl: String): String? {
        val value = raw.trim().replace("&amp;", "&").replace("\\\\/", "/").trim().removeSurrounding("'").removeSurrounding("\"")
        if (value.isBlank() || value.startsWith("javascript:", true) || value == "#") return null
        return try { pageUrl.toHttpUrl().resolve(value)?.toString() } catch (_: Throwable) { null }
    }

    private suspend fun document(url: String, referer: String? = null): Document {
        return client.get(
            url,
            requestHeaders(referer),
            CacheControl.FORCE_NETWORK,
        ).use { response ->
            Jsoup.parse(response.body.string(), response.request.url.toString())
        }
    }

    private fun Element.imageUrl(): String? {
        val image = selectFirst("img") ?: return null
        return image.attr("abs:data-src").ifBlank { image.attr("abs:data-original") }.ifBlank {
            image.attr("abs:src").takeUnless { it.contains("blank", true) }.orEmpty()
        }.let { value -> if (value.startsWith("http")) value else null }
    }

    private fun sitePath(rawUrl: String, pageUrl: String): String? {
        val resolved = resolveUrl(rawUrl, pageUrl) ?: return null
        return try {
            val url = resolved.toHttpUrl()
            url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
        } catch (_: Throwable) {
            null
        }
    }

    private fun normalizeEpisodeUrl(url: String): String =
        url.replace(Regex("-\\d+/?$"), "").trimEnd('/')

    private fun cleanSeriesTitle(title: String): String =
        title.replace(Regex("\\s*[-–—]?\\s*الحلقة\\s*\\d+.*$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun animeFromElement(element: Element): SAnime? {
        val link = if (element.tagName() == "a") element else element.selectFirst("a[href]")
            ?: return null
        val image = element.selectFirst("img") ?: link.selectFirst("img")
        val title = element.selectFirst(".h1, .h4, .h5, .title")?.text()?.trim()
            .orEmpty()
            .ifBlank { image?.attr("alt")?.trim().orEmpty() }
            .ifBlank { link.text().trim() }
            .ifBlank { element.text().trim() }
            .ifBlank { return null }
        val itemUrl = link.absUrl("href").takeIf { it.startsWith("http") } ?: return null
        var posterRaw: String? = null
        if (image != null) {
            val imageAttributes = arrayOf("data-src", "data-original", "data-lazy-src", "src")
            for (attribute in imageAttributes) {
                val candidate: String = image.attr(attribute)
                if (candidate.isNotBlank() && !candidate.contains("blank", ignoreCase = true)) {
                    posterRaw = candidate
                    break
                }
            }
        }
        val poster = posterRaw?.let { resolveUrl(it, itemUrl) }

        return SAnime.create().apply {
            url = itemUrl
            this.title = cleanSeriesTitle(title).ifBlank { title }
            thumbnail_url = poster
        }
    }

    private fun Document.cards(): List<SAnime> =
        select(
            "div#postList div.postDiv, div#postList div.col-xl-2, " +
                "div.postDiv, .blockMovie, .epDivHome, article, " +
                "#homeSlide .swiper-slide, section#blockList .postDiv, " +
                "section#blockList .blockMovie, .itemviews .postDiv",
        )
            .mapNotNull(::animeFromElement)
            .distinctBy { it.url.substringBefore("?").trimEnd('/') }

    private suspend fun browse(path: String): AnimesPage {
        val doc = document("$baseUrl$path") ?: return AnimesPage(emptyList(), false)
        val items = doc.cards()
        val hasNext = doc.selectFirst("ul.pagination li.active + li a.page-link") != null
        return AnimesPage(items, hasNext)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage =
        browse(if (page == 1) "/main" else "/anime/page/$page")

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        browse(if (page == 1) "/most_recent" else "/most_recent/page/$page")

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        if (query.isBlank()) return getPopularAnime(page)
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val searchUrl = if (page == 1) "$baseUrl/?s=$q" else "$baseUrl/page/$page/?s=$q"
        val doc = document(searchUrl) ?: return AnimesPage(emptyList(), false)
        val items = doc.cards()
        val hasNext = doc.selectFirst("ul.pagination li.active + li a.page-link") != null
        return AnimesPage(items, hasNext)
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
        val doc = document(anime.url)
        val seasonCards = doc.select("#seasonList div.col-xl-2")

        if (seasonCards.isEmpty()) {
            val elements = doc.select("div.epAll a")
            if (elements.isEmpty()) {
                return doc.select("div.shortLink").mapNotNull { element ->
                    val rawUrl = element.selectFirst("span#liskSh")?.text()?.trim()
                        .orEmpty()
                        .ifBlank { element.selectFirst("a[href]")?.attr("href").orEmpty() }
                    val episodePath = sitePath(rawUrl, anime.url) ?: return@mapNotNull null
                    SEpisode.create().apply {
                        url = episodePath
                        name = "مشاهدة"
                    }
                }
            }

            return elements.mapNotNull { element ->
                val episodePath = sitePath(element.attr("href"), anime.url) ?: return@mapNotNull null
                SEpisode.create().apply {
                    url = episodePath
                    name = element.text().trim()
                    episode_number = Regex("""\d+(?:\.\d+)?""")
                        .find(element.text())?.value?.toFloatOrNull() ?: -1f
                }
            }.reversed()
        }

        val episodes = mutableListOf<SEpisode>()
        for (season in seasonCards) {
            val seasonDocument = if (season.selectFirst("div.seasonDiv.active") != null) {
                doc
            } else {
                val onclick = season.selectFirst("div.seasonDiv")?.attr("onclick").orEmpty()
                val seasonPathRaw = Regex("""['"]([^'"]+)['"]""")
                    .find(onclick)?.groupValues?.get(1) ?: continue
                val seasonUrl = resolveUrl(seasonPathRaw, anime.url) ?: continue
                document(seasonUrl)
            }

            val seasonName = seasonDocument.select("div.seasonDiv.active > div.title").text().trim()
            seasonDocument.select("div.epAll a").forEach { element ->
                val episodePath = sitePath(element.attr("href"), seasonDocument.location()) ?: return@forEach
                episodes += SEpisode.create().apply {
                    url = episodePath
                    name = listOf(seasonName, element.text().trim())
                        .filter { it.isNotBlank() }
                        .joinToString(" : ")
                    episode_number = Regex("""\d+(?:\.\d+)?""")
                        .find(element.text())?.value?.toFloatOrNull() ?: -1f
                }
            }
        }

        return episodes.asReversed().distinctBy { it.url }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = if (episode.url.startsWith("http", true)) episode.url else "$baseUrl${episode.url}"
        val doc = document(episodeUrl)
        val serverUrlRegex = Regex("""['"](https?://[^'"]+)['"]""", RegexOption.IGNORE_CASE)

        return doc.select("li:contains(سيرفر)").mapNotNull { element ->
            val rawUrl = serverUrlRegex.find(element.attr("onclick"))
                ?.groupValues?.get(1)
                ?: return@mapNotNull null
            Hoster(
                hosterUrl = rawUrl,
                hosterName = element.text().trim().ifBlank { "سيرفر" },
            )
        }.distinctBy { it.hosterUrl }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        // Match the reference FaselHD request flow: the player page is requested
        // with the source's root Referer, not the player URL as its own Referer.
        val playerDoc = document(hoster.hosterUrl) 
        val scriptData = playerDoc.select(
            "script:containsData(video), script:containsData(mainPlayer)",
        ).joinToString("\n") { it.data() }
        val html = (scriptData + "\n" + playerDoc.html())
            .replace("\\\\/", "/")
            .replace("\\\\u0026", "&")
            .replace("&amp;", "&")

        val rawUrls = playlistRegex.findAll(html)
            .map { it.value.trim().removeSurrounding("\\\"") }
            .toList()

        val urls = rawUrls.mapNotNull { raw ->
            val normalized = if (raw.startsWith("//")) "https:$raw" else raw
            resolveUrl(normalized, hoster.hosterUrl)
        }.filter { it.contains(".m3u8", true) }.distinct()

        return urls.map { url ->
            val quality = Regex("""(2160|1440|1080|720|480|360)(?:p)?""", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.get(1)?.toIntOrNull()
            Video(
                videoUrl = url,
                videoTitle = quality?.let { "${it}p" } ?: hoster.hosterName,
                resolution = quality,
                headers = requestHeaders(),
            )
        }
    }
}
