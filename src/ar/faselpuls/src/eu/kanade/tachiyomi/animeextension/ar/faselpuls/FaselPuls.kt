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
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class FaselPuls : Source() {

    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit

    override val name = "FaselPuls"
    override val lang = "ar"
    override val baseUrl = "https://web12316x.faselhdx.life"
    override val supportsLatest = true

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"

    private val requestHeadersBase = Headers.headersOf(
        "User-Agent", userAgent,
        "Accept-Language", "ar,en-US;q=0.9,en;q=0.8",
    )

    private val playlistRegex = Regex(
        """https?://[^\s"'<>\\]+?\.m3u8(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE,
    )

    private suspend fun document(url: String, referer: String? = null): Document? = try {
        val requestHeaders = requestHeadersBase.newBuilder().apply {
            referer?.let { set("Referer", it) }
        }.build()
        val response = client.get(url.toHttpUrl(), requestHeaders)
        if (response.code == 429) return null
        Jsoup.parse(response.body.string(), response.request.url.toString())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun Element.imageUrl(): String? {
        val image = selectFirst("img") ?: return null
        return image.attr("abs:data-src").ifBlank {
            image.attr("abs:src")
        }.let { value -> if (value.startsWith("http")) value else null }
    }

    private fun Element.toAnime(): SAnime? {
        val link = selectFirst("a[href*='/episodes/']") ?: selectFirst("a[href]") ?: return null
        val url = link.attr("abs:href").let { value ->
            if (value.contains("/episodes/")) value else return null
        }
        val title = link.text().trim().ifBlank {
            selectFirst("h2, h3, .title")?.text()?.trim().orEmpty()
        }.ifBlank { return null }

        return SAnime.create().apply {
            this.url = url
            this.title = title
            thumbnail_url = imageUrl()
        }
    }

    private fun Document.cards(): List<SAnime> {
        val cards = select("div.postDiv")
        val source = if (cards.isNotEmpty()) cards else select("article, .item")
        return source.mapNotNull { it.toAnime() }.distinctBy { it.url }
    }

    private suspend fun browse(path: String, page: Int): AnimesPage {
        val url = baseUrl + path + if (page > 1) "/page/$page" else ""
        val doc = document(url) ?: return AnimesPage(emptyList(), false)
        val items = doc.cards()
        val hasNext = doc.selectFirst("a.page-link[href*='/page/']") != null &&
            doc.select("a[href*='/episodes/']").size >= 12
        return AnimesPage(items, hasNext)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = browse("/episodes", page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browse("/episodes", page)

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
            title = doc.selectFirst("h1.title, h1")?.text()?.trim() ?: title
            description = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
            val posterImage = doc.selectFirst("div.poster img, .poster img, img[src*='wp-content/uploads']")
            if (posterImage != null) {
                val posterUrl = posterImage.attr("abs:src")
                if (posterUrl.isNotBlank()) thumbnail_url = posterUrl
            }
            status = SAnime.UNKNOWN
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> =
        listOf(
            SEpisode.create().apply {
                url = anime.url
                name = anime.title
                episode_number = 1f
            },
        )

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        listOf(Hoster(hosterUrl = episode.url, hosterName = "FaselPuls"))

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val episodeDoc = document(hoster.hosterUrl) ?: return emptyList()
        val playerFrame = episodeDoc.selectFirst("iframe[name=player_iframe]") ?: return emptyList()
        var playerUrl = playerFrame.attr("abs:data-src")
        if (playerUrl.isBlank()) playerUrl = playerFrame.attr("abs:src")
        if (playerUrl.isBlank()) return emptyList()

        val playerDoc = document(playerUrl, hoster.hosterUrl) ?: return emptyList()
        val html = playerDoc.html()
        val urls = playlistRegex.findAll(html)
            .map { it.value.replace("&amp;", "&") }
            .distinct()
            .toList()

        return urls.mapNotNull { url ->
            val quality = Regex("""(360|480|720|1080|1440|2160)""")
                .find(url.substringBefore('?'))?.groupValues?.get(1)?.toIntOrNull()
            Video(
                videoUrl = url,
                videoTitle = quality?.let { "FaselPuls $it" } ?: "FaselPuls",
                resolution = quality,
                headers = requestHeadersBase.newBuilder()
                    .set("Referer", playerUrl)
                    .build(),
            )
        }
    }
}
