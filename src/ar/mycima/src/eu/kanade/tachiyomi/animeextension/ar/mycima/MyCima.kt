package eu.kanade.tachiyomi.animeextension.ar.mycima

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

class MyCima : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit

    override val name = "MyCima"
    override val lang = "ar"
    override val baseUrl = "https://mycima.living"
    override val supportsLatest = true

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private suspend fun getDoc(url: String): Document? = try {
        val response = client.get(
            url.toHttpUrl(),
            Headers.headersOf(
                "User-Agent", userAgent,
                "Accept-Language", "ar,en-US;q=0.9,en;q=0.8"
            )
        )
        val html = response.body.string()
        val doc = Jsoup.parse(html, response.request.url.toString())
        val title = doc.title()
        // Do not attempt to solve or bypass access challenges.
        if (title.contains("Just a moment", true) ||
            title.contains("Attention Required", true) ||
            html.contains("cf-turnstile", true) ||
            html.contains("challenge-platform", true)
        ) null else doc
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun Element.poster(): String? {
        val bg = selectFirst("span.BG--GridItem")
        val style = bg?.attr("style")?.ifBlank { null } ?: bg?.attr("data-lazy-style")
        val fromStyle = style?.let {
            Regex("""url\((.*?)\)""").find(it)?.groupValues?.get(1)?.removeSurrounding("'")?.trim('"', ' ')
        }
        val img = selectFirst("img")
        return fromStyle?.takeIf { it.startsWith("http") }
            ?: img?.let { it.attr("abs:data-src").ifBlank { it.attr("abs:src") } }
                ?.takeIf { it.startsWith("http") }
    }

    private fun Element.toAnime(): SAnime? {
        val link: Element = select("div.Thumb--GridItem a[href]").firstOrNull()
            ?: select("a[href]").firstOrNull()
            ?: return null
        val href: String = link.attr("abs:href")
        if (href.isBlank()) return null
        val title = link.selectFirst("strong")?.ownText()?.trim()
            ?.ifBlank { null } ?: link.attr("title").ifBlank { link.text().trim() }
        if (title.isBlank()) return null
        return SAnime.create().apply {
            url = href
            this.title = title
            thumbnail_url = poster()
        }
    }

    private fun Document.cards(): List<SAnime> =
        select("div.Grid--WecimaPosts div.GridItem, div#MainFiltar div.GridItem, div.Slider--Grid div.GridItem")
            .mapNotNull { it.toAnime() }
            .distinctBy { it.url }

    override suspend fun getPopularAnime(page: Int): AnimesPage = browse("movies", page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browse("series", page)

    private suspend fun browse(path: String, page: Int): AnimesPage {
        val url = "$baseUrl/$path/" + if (page > 1) "page/$page/" else ""
        val doc = getDoc(url) ?: return AnimesPage(emptyList(), false)
        val items = doc.cards()
        return AnimesPage(items, items.isNotEmpty() && page < 100)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$baseUrl/filtering/?keywords=$q" + if (page > 1) "&page=$page" else ""
        val doc = getDoc(url) ?: return AnimesPage(emptyList(), false)
        val items = doc.cards()
        return AnimesPage(items, items.isNotEmpty() && page < 100)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = getDoc(anime.url) ?: throw Exception("تعذر تحميل صفحة MyCima")
        return anime.apply {
            title = doc.selectFirst("div.Title--Content--Single-begin > h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                ?: title
            description = doc.selectFirst("div.StoryMovieContent")?.text()?.trim()
                ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
            genre = doc.select("ul.Terms--Content--Single-begin li:has(span:contains(النوع)) p a")
                .map { it.text().trim() }.filter { it.isNotBlank() }.joinToString(", ")
                .takeIf { it.isNotBlank() }
            thumbnail_url = doc.select("wecima.separated--top").firstOrNull()?.let { el: Element ->
                Regex("""url\((.*?)\)""").find(el.attr("style").ifBlank { el.attr("data-lazy-style") })
                    ?.groupValues?.get(1)?.removeSurrounding("'")?.trim('"', ' ')
            }?.takeIf { it.startsWith("http") } ?: thumbnail_url
            status = SAnime.UNKNOWN
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val doc = getDoc(anime.url) ?: return emptyList()
        val anchors = doc.select(
            "div.EpisodesList a[href], .Seasons--Episodes a[href*='/episode/'], a.episode[href]"
        )
        val episodes = anchors.mapNotNull { a: Element ->
            val href: String = a.attr("abs:href")
            if (href.isBlank()) return@mapNotNull null
            val label = a.selectFirst(".episodetitle")?.text()?.trim()
                ?: a.attr("title").ifBlank { a.text().trim() }
            val number = Regex("""\d+""").findAll(label).lastOrNull()?.value?.toFloatOrNull()
            SEpisode.create().apply {
                url = href
                name = label.ifBlank { "حلقة" }
                episode_number = number ?: 0f
                scanlator = null
            }
        }.distinctBy { it.url }
        if (episodes.isNotEmpty()) return episodes.sortedBy { it.episode_number }

        // Movies are represented as a single episode entry; no protected playback links are extracted.
        if (doc.selectFirst("div.Title--Content--Single-begin") != null) {
            return listOf(SEpisode.create().apply {
                url = anime.url
                name = "فيلم"
                episode_number = 1f
            })
        }
        return emptyList()
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> = emptyList()

    override suspend fun getVideoList(hoster: Hoster): List<Video> = emptyList()
}
