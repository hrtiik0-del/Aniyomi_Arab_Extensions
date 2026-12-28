package eu.kanade.tachiyomi.animeextension.ar.wecima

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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class Wecima : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "Wecima"
    override val lang = "ar"
    override val baseUrl = "https://wecima.tips"
    override val supportsLatest = true

    private val ua = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private fun headers(ref: String? = null) = Headers.Builder()
        .add("User-Agent", ua)
        .add("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .add("Accept-Language", "ar,en-US;q=0.9")
        .apply { ref?.let { add("Referer", it) } }
        .build()

    private suspend fun body(url: String, ref: String? = null): Pair<String, String> {
        try {
            val response = client.get(
                url.toHttpUrl(),
                headers(ref ?: "$baseUrl/"),
                ensureSuccess = false,
            )
            if (!response.isSuccessful) {
                throw Exception("Wecima: HTTP " + response.code)
            }
            val html = response.body.string()
            if (html.isBlank()) throw Exception("Wecima: استلمت صفحة فارغة من الموقع")
            return html to response.request.url.toString()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e.message?.startsWith("Wecima:") == true) throw e
            throw Exception("Wecima: تعذر جلب الصفحة (" + (e.message ?: "خطأ اتصال") + ")", e)
        }
    }

    private suspend fun page(url: String, ref: String? = null): Document {
        val data = body(url, ref)
        return Jsoup.parse(data.first, data.second)
    }

    private fun Element.toAnime(): SAnime? {
        val a = if (tagName() == "a") this else selectFirst("a[href]") ?: return null
        val href = a.attr("abs:href").ifBlank { a.attr("href") }
        val parsed = href.toHttpUrlOrNull() ?: return null
        val path = parsed.encodedPath.lowercase()
        if (!listOf("/watch/", "/movie/", "/series/", "/anime/").any { path.contains(it) }) return null

        val card = a.closest("article, .MovieBlock, .GridItem, .Thumb--GridItem, .PostItem, li") ?: a.parent()?.parent() ?: a.parent() ?: a
        val img = a.selectFirst("img") ?: card.selectFirst("img")
        val image = img?.let {
            sequenceOf("data-src", "data-lazy-src", "data-original", "data-lazy", "src", "srcset")
                .map { attr -> it.attr("abs:$attr").ifBlank { it.attr(attr) } }
                .firstOrNull { value -> value.isNotBlank() }
                ?.substringBefore(",")?.substringBefore(" ")?.trim()
        }.orEmpty()
        val slugTitle = parsed.pathSegments.lastOrNull().orEmpty()
            .substringBeforeLast(".").replace(Regex("[-_]+"), " ")
            .replace(Regex("\\s+"), " ").trim()
        val title = sequenceOf(
            a.attr("title"),
            a.attr("aria-label"),
            a.attr("data-title"),
            a.selectFirst("h1,h2,h3,h4,.Title,.title,.name")?.text(),
            img?.attr("alt"),
            card.selectFirst("h1,h2,h3,h4,.Title,.title,.name")?.text(),
            a.text(),
            card.text(),
            slugTitle,
        ).map { it?.trim()?.replace(Regex("\\s+"), " ").orEmpty() }
            .firstOrNull { it.isNotBlank() } ?: return null

        return SAnime.create().apply {
            url = href
            this.title = title
            thumbnail_url = image
        }
    }

    private fun Document.cards(): List<SAnime> {
        // The current public catalog uses /watch/{slug} links. Resolve them
        // against the final page host so redirects to the site's canonical
        // hostname do not cause every result to be discarded.
        val pageHost = location().toHttpUrlOrNull()?.host?.removePrefix("www.")
            ?: baseUrl.toHttpUrl().host.removePrefix("www.")
        return select("a[href]")
            .mapNotNull { a ->
                val parsed = a.attr("abs:href").toHttpUrlOrNull() ?: return@mapNotNull null
                val path = parsed.encodedPath.lowercase()
                val sameSite = parsed.host.removePrefix("www.") == pageHost
                if (sameSite && listOf("/watch/", "/movie/", "/series/", "/anime/").any { path.contains(it) }) {
                    a.toAnime()
                } else null
            }
            .distinctBy { it.url }
    }

    private fun Document.hasNextPage(): Boolean =
        select("a[href]").any { a ->
            val label = a.text().trim()
            val href = a.attr("abs:href")
            label == "»" || label == "التالي" || (href.contains("/page/") && href != location())
        }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        // Verified current Wecima trending catalog route: /trends.
        val url = if (page > 1) "$baseUrl/trends/page/$page" else "$baseUrl/trends"
        val doc = page(url)
        val items = doc.cards()
        return AnimesPage(items, doc.hasNextPage())
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        // Verified current Wecima latest catalog route: /movies.
        val url = if (page > 1) "$baseUrl/movies/page/$page" else "$baseUrl/movies"
        val doc = page(url)
        val items = doc.cards()
        return AnimesPage(items, doc.hasNextPage())
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val url = if (page > 1) "$baseUrl/?s=$q&paged=$page" else "$baseUrl/?s=$q"
        val doc = page(url)
        val items = doc.cards()
        return AnimesPage(items, doc.hasNextPage())
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = page(anime.url)
        return anime.apply {
            title = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() } ?: title
            description = doc.selectFirst(".Story,.story,.Description,.description,[itemprop=description]")?.text()?.trim()
                ?: doc.selectFirst("meta[name=description]")?.attr("content")
            thumbnail_url = doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { thumbnail_url } ?: thumbnail_url
            genre = doc.select("a[href*='/category/'],a[href*='/genre/'],.Genres a")
                .map { it.text().trim() }.filter { it.isNotBlank() }.distinct().joinToString(", ")
            status = SAnime.UNKNOWN
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val doc = page(anime.url)
        val seen = mutableSetOf<String>()
        val episodes = doc.select("a[href*='/watch/'],a[href*='/episode/']").mapNotNull { a ->
            val href = a.attr("abs:href")
            val label = a.text().trim().ifBlank { a.attr("title").trim() }
            if (!href.startsWith(baseUrl) || label.isBlank() || !seen.add(href)) return@mapNotNull null
            val number = Regex("\\d+").find(label)?.value?.toFloatOrNull() ?: seen.size.toFloat()
            SEpisode.create().apply {
                url = href
                name = label
                episode_number = number
                preview_url = a.selectFirst("img")?.attr("abs:src")
            }
        }
        if (episodes.isNotEmpty()) return episodes.sortedBy { it.episode_number }
        val watch = doc.selectFirst("a[href*='/watch/'],a[href*='/watch-']")?.attr("abs:href") ?: return emptyList()
        return listOf(SEpisode.create().apply {
            url = watch
            name = "مشاهدة"
            episode_number = 1f
        })
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val doc = page(episode.url)
        val hosters = doc.select("iframe[src],[data-url],[data-link],[data-embed],a[href]")
            .mapNotNull { el ->
                val raw = when {
                    el.hasAttr("src") -> el.attr("abs:src")
                    el.hasAttr("data-url") -> el.attr("abs:data-url")
                    el.hasAttr("data-link") -> el.attr("abs:data-link")
                    el.hasAttr("data-embed") -> el.attr("abs:data-embed")
                    else -> el.attr("abs:href")
                }.trim()
                val parsed = raw.toHttpUrlOrNull() ?: return@mapNotNull null
                if (parsed.scheme !in listOf("http", "https")) return@mapNotNull null
                // Keep player URLs from the same site too; some Wecima pages
                // expose the actual player through an internal watch route.
                val label = el.text().trim().ifBlank {
                    el.attr("title").ifBlank { "سيرفر تشغيل" }
                }
                Hoster(hosterUrl = parsed.toString(), hosterName = label.take(80))
            }
            .distinctBy { it.hosterUrl }

        // Some titles expose the player only after opening the episode page.
        // Returning that page lets getVideoList inspect its public HTML embeds.
        return hosters.ifEmpty {
            listOf(Hoster(hosterUrl = episode.url, hosterName = "Wecima"))
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl
        val parsed = url.toHttpUrlOrNull() ?: return emptyList()
        val data = body(url, "$baseUrl/")
        val doc = Jsoup.parse(data.first, data.second)
        val streams = linkedSetOf<String>()
        doc.select("video[src],source[src],a[href]").forEach { el ->
            val candidate = if (el.hasAttr("src")) el.attr("abs:src") else el.attr("abs:href")
            if (candidate.startsWith("http") && listOf(".m3u8", ".mp4", ".webm", ".mpd").any { candidate.contains(it, true) }) {
                streams.add(candidate)
            }
        }
        if (streams.isEmpty()) {
            doc.select("iframe[src]").map { it.attr("abs:src") }
                .filter { it.startsWith("http") && it.toHttpUrlOrNull()?.host != parsed.host }
                .distinct().take(4).forEach { iframe ->
                    val embedded = try { body(iframe, url) } catch (_: Exception) { return@forEach }
                    Jsoup.parse(embedded.first, embedded.second).select("video[src],source[src]").forEach { el ->
                        val stream = el.attr("abs:src")
                        if (stream.contains(".m3u8", true) || stream.contains(".mp4", true)) streams.add(stream)
                    }
                }
        }
        return streams.map { stream ->
            val quality = Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE).find(stream)?.groupValues?.get(1)?.toIntOrNull()
            Video(
                videoUrl = stream,
                videoTitle = hoster.hosterName + " - " + (quality?.let { it.toString() + "p" } ?: "مباشر"),
                resolution = quality,
                headers = Headers.headersOf("User-Agent", ua, "Referer", url)
            )
        }.distinctBy { it.videoUrl }
    }
}
