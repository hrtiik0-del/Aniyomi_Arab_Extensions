package eu.kanade.tachiyomi.animeextension.ar.faselplus

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import extensions.utils.Source
import extensions.utils.get
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlinx.coroutines.CancellationException

class FaselPlus : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "FaselPlus"
    override val lang = "ar"
    override val baseUrl = "https://www.faselhd.cc"
    override val supportsLatest = true

    private val userAgent = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val requestHeaders = Headers.headersOf(
        "User-Agent", userAgent,
        "Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language", "ar,en-US;q=0.9,en;q=0.8",
        "Referer", "$baseUrl/",
    )

    private fun absolute(raw: String?, from: String = baseUrl): String {
        if (raw.isNullOrBlank()) return ""
        return runCatching {
            val value = raw.trim().replace("&amp;", "&")
            when {
                value.startsWith("//") -> "https:$value"
                value.startsWith("http://") || value.startsWith("https://") -> value
                else -> from.toHttpUrl().resolve(value)?.toString().orEmpty()
            }
        }.getOrDefault("")
    }

    private suspend fun document(url: String): Document {
        try {
            val response = client.get(url, requestHeaders, ensureSuccess = false)
            response.use {
                val html = it.body.string()
                val finalUrl = it.request.url.toString()
                val lower = html.lowercase()
                // Ignore ordinary Cloudflare scripts and analytics; detect only challenge interstitials.
                val challenge = lower.contains("just a moment") ||
                    lower.contains("cf-challenge") ||
                    lower.contains("cf-chl-") ||
                    lower.contains("challenge-platform") ||
                    lower.contains("checking your browser") ||
                    lower.contains("enable javascript and cookies to continue")
                if (challenge || it.code == 403 || it.code == 503) {
                    throw Exception("تعذر الوصول إلى FaselPlus من اتصال الإضافة (HTTP " + it.code + "). قد تكون هناك صفحة حماية مستقلة عن WebView.")
                }
                if (!it.isSuccessful) {
                    throw Exception("تعذر تحميل FaselPlus (HTTP ${it.code}).")
                }
                return Jsoup.parse(html, finalUrl)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e.message?.contains("طلب تحققًا أمنيًا") == true ||
                e.message?.contains("HTTP") == true
            ) throw e
            throw Exception("تعذر الاتصال بموقع FaselPlus: ${e.message ?: "خطأ شبكة"}")
        }
    }

    private fun Element.toAnime(): SAnime? {
        val href = absolute(attr("href"))
        if (href.isBlank()) return null
        val image: Element? = selectFirst("img")
        val title = image?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: attr("title").trim().takeIf { it.isNotBlank() }
            ?: text().trim().takeIf { it.isNotBlank() }
            ?: return null
        val poster: String = if (image == null) "" else absolute(
            image.attr("data-src").ifBlank {
                image.attr("data-lazy-src").ifBlank { image.attr("src") }
            },
        )
        return SAnime.create().apply {
            url = href
            this.title = title
            thumbnail_url = poster.takeIf { it.isNotBlank() }
        }
    }

    private fun Document.animePage(): AnimesPage {
        val items = select("div#postList div.col-xl-2 a[href], div#postList a[href]")
            .mapNotNull { it.toAnime() }
            .distinctBy { it.url }
        val next = selectFirst("ul.pagination li.active + li a.page-link") != null
        return AnimesPage(items, next)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage =
        document("$baseUrl/anime/page/$page").animePage()

    override suspend fun getLatestUpdates(page: Int): AnimesPage =
        document("$baseUrl/most_recent/page/$page").animePage()

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (query.isBlank()) return getPopularAnime(page)
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("page")
            .addPathSegment(page.toString())
            .addQueryParameter("s", query)
            .build()
        return document(url.toString()).animePage()
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val doc = document(anime.url)
        return anime.apply {
            title = doc.selectFirst("meta[itemprop=name]")?.attr("content")
                ?.takeIf { it.isNotBlank() } ?: doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() } ?: title
            genre = doc.select("span:contains(تصنيف) > a, span:contains(مستوى) > a")
                .joinToString { it.text() }.takeIf { it.isNotBlank() }
            val cover = absolute(doc.selectFirst("div.posterImg img.poster")?.attr("src"))
                .ifBlank {
                    absolute(doc.selectFirst("div.col-xl-2 > div.seasonDiv:nth-child(1) > img")?.attr("data-src"))
                }.takeIf { it.isNotBlank() }
            thumbnail_url = cover ?: thumbnail_url
            description = doc.selectFirst("div.singleDesc")?.text()?.takeIf { it.isNotBlank() }
            initialized = true
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val doc = document(anime.url)
        val seasons = doc.select("div#seasonList div.col-xl-2")
        if (seasons.isEmpty()) {
            val entries = doc.select("div.epAll a[href]")
            if (entries.isNotEmpty()) return entries.mapIndexedNotNull { index, el ->
                episodeFrom(el, index, anime.title)
            }.reversed()
            val shortLink = doc.selectFirst("div.shortLink span#liskSh")?.text()?.trim()
            if (!shortLink.isNullOrBlank()) {
                return listOf(SEpisode.create().apply {
                    url = absolute(shortLink, anime.url)
                    name = "مشاهدة"
                    episode_number = 1f
                })
            }
            return emptyList()
        }

        val result = mutableListOf<SEpisode>()
        for (season in seasons) {
            val seasonDoc = if (season.selectFirst("div.seasonDiv.active") != null) {
                doc
            } else {
                val target = Regex("""['"]([^'"]+)['"]""")
                    .find(season.selectFirst("div.seasonDiv")?.attr("onclick").orEmpty())
                    ?.groupValues?.get(1)
                    ?.let { absolute(it, anime.url) }
                    ?: continue
                document(target)
            }
            seasonDoc.select("div.epAll a[href]").forEachIndexed { index, el ->
                episodeFrom(el, index, anime.title)?.let(result::add)
            }
        }
        return result.reversed().distinctBy { it.url }
    }

    private fun episodeFrom(element: Element, index: Int, title: String): SEpisode? {
        val href = absolute(element.attr("href"))
        if (href.isBlank()) return null
        val label = element.text().trim().ifBlank { "الحلقة ${index + 1}" }
        val number = Regex("""\d+(?:\.\d+)?""").find(label)?.value?.toFloatOrNull() ?: (index + 1).toFloat()
        return SEpisode.create().apply {
            url = href
            name = "$title : $label"
            episode_number = number
        }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val doc = document(episode.url)
        return doc.select("li:contains(سيرفر)").mapNotNull { element ->
            val link = Regex("""['"](https?://[^'"]+)['"]""")
                .find(element.attr("onclick"))?.groupValues?.get(1)
                ?: element.selectFirst("a[href]")?.attr("href")
                ?: return@mapNotNull null
            val url = absolute(link, episode.url)
            if (url.isBlank()) null else Hoster(hosterUrl = url, hosterName = element.text().trim().ifBlank { "سيرفر" })
        }.distinctBy { it.hosterUrl }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val doc = document(hoster.hosterUrl)
        val text = buildString {
            append(doc.html())
            doc.select("script").forEach { append('\n').append(it.data()).append('\n').append(it.html()) }
        }
        val regex = Regex(
            """(?:(?:https?:)?//|/)[^"'\\\s<>]+?\.(?:m3u8|mp4)(?:\?[^"'\\\s<>]*)?""",
            RegexOption.IGNORE_CASE,
        )
        val links = regex.findAll(text).map { absolute(it.value, hoster.hosterUrl) }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .distinct().toList()
        return links.map { link ->
            val quality = Regex("""(1080|720|480|360)""").find(link)?.groupValues?.get(1)?.toIntOrNull()
            Video(
                videoUrl = link,
                videoTitle = "${hoster.hosterName}${quality?.let { " $it" } ?: ""}",
                resolution = quality,
                headers = Headers.headersOf("User-Agent", userAgent, "Referer", hoster.hosterUrl),
            )
        }
    }
}
