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
import kotlinx.coroutines.delay

class FaselPlus : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "FaselPlus"
    override val lang = "ar"
    override val baseUrl = "https://web12300x.faselhdx.life"
    override val supportsLatest = true

    private val userAgent = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    // Use the same ordinary request headers as the working FaselHD source.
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
            // The site may temporarily rate-limit requests. Respect Retry-After and retry a small
            // number of times; this does not bypass Cloudflare or other server-side restrictions.
            repeat(3) { attempt ->
                val response = client.get(url, requestHeaders, ensureSuccess = false)
                if (response.code == 429 && attempt < 2) {
                    val waitSeconds = response.header("Retry-After")
                        ?.toLongOrNull()
                        ?.coerceIn(1L, 30L)
                        ?: (3L * (attempt + 1))
                    response.close()
                    delay(waitSeconds * 1000L)
                    return@repeat
                }
                response.use {
                    if (!it.isSuccessful) {
                        throw Exception("تعذر تحميل FaselPlus (HTTP ${it.code}).")
                    }
                    val html = it.body.string()
                    return Jsoup.parse(html, it.request.url.toString())
                }
            }
            throw Exception("الخادم يرفض الطلبات المتكررة (HTTP 429). انتظر قليلاً ثم أعد المحاولة.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw Exception("تعذر تحميل صفحة FaselPlus: ${e.message ?: "خطأ شبكة"}")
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

        // Follow FaselHD's exact player-script selection instead of scanning the whole page.
        val playerScript = doc.selectFirst("script:containsData(video), script:containsData(mainPlayer)")
            ?.let { it.data().ifBlank { it.html() } }
            .orEmpty()
        if (playerScript.isBlank()) return emptyList()

        // FaselHD deobfuscates this script before searching for the HLS playlist.
        val decodedScript = unpackPackedScript(playerScript) ?: playerScript
        val normalizedScript = decodedScript
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\x3A", ":")
            .replace("\\x2F", "/")

        val playlist = Regex("""(?i)(?:https?:)?//[^"'\s<>]+?\.m3u8(?:[?#][^"'\s<>]*)?""")
            .find(normalizedScript)?.value
            ?: return emptyList()
        val playlistUrl = if (playlist.startsWith("//")) "https:$playlist" else absolute(playlist, hoster.hosterUrl)

        return extractHlsVideos(playlistUrl, hoster).distinctBy { it.videoUrl }
    }

    // Resolve HLS master playlists into quality streams without unavailable external dependencies.
    private suspend fun extractHlsVideos(playlistUrl: String, hoster: Hoster): List<Video> {
        val playlistHeaders = Headers.headersOf(
            "User-Agent", userAgent,
            "Referer", hoster.hosterUrl,
            "Accept", "*/*",
        )
        val playlistText = try {
            val response = client.get(playlistUrl, playlistHeaders, ensureSuccess = false)
            response.use {
                if (!it.isSuccessful) return listOf(Video(
                    videoUrl = playlistUrl,
                    videoTitle = hoster.hosterName,
                    headers = playlistHeaders,
                ))
                it.body.string()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return listOf(Video(
                videoUrl = playlistUrl,
                videoTitle = hoster.hosterName,
                headers = playlistHeaders,
            ))
        }

        if (!playlistText.trimStart().startsWith("#EXTM3U")) return emptyList()
        val lines = playlistText.lines()
        val variants = mutableListOf<Video>()
        for (index in lines.indices) {
            val info = lines[index].trim()
            if (!info.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) continue
            val uri = lines.drop(index + 1).firstOrNull {
                it.isNotBlank() && !it.trim().startsWith("#")
            }?.trim() ?: continue
            val streamUrl = absolute(uri, playlistUrl)
            if (streamUrl.isBlank()) continue
            val height = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
                .find(info)?.groupValues?.get(1)?.toIntOrNull()
            val bandwidth = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
                .find(info)?.groupValues?.get(1)?.toLongOrNull()
            val label = height?.let { "${it}p" }
                ?: bandwidth?.let { "${it / 1000L}kbps" }
                ?: "HLS"
            variants += Video(
                videoUrl = streamUrl,
                videoTitle = "${hoster.hosterName} $label",
                resolution = height,
                headers = playlistHeaders,
            )
        }
        return variants.ifEmpty {
            listOf(Video(
                videoUrl = playlistUrl,
                videoTitle = "${hoster.hosterName} HLS",
                headers = playlistHeaders,
            ))
        }
    }

    /**
     * Decode the Dean Edwards packer used by the site's embedded player.
     * This parses the player script and does not bypass site protection.
     */
    private fun unpackPackedScript(source: String): String? {
        val match = PACKED_SCRIPT.find(source) ?: return null
        var result = unescapePackedJs(match.groupValues[1])
        val radix = match.groupValues[2].toIntOrNull() ?: return null
        val count = match.groupValues[3].toIntOrNull() ?: return null
        val words = match.groupValues[4].split('|')
        if (radix !in 2..62 || count < 1 || count > 10000) return null

        for (index in count - 1 downTo 0) {
            val word = words.getOrNull(index)?.takeIf { it.isNotEmpty() } ?: continue
            val token = encodePackedIndex(index, radix)
            result = result.replace(Regex("\\b" + Regex.escape(token) + "\\b"), word)
        }
        return result
    }

    private fun unescapePackedJs(value: String): String = buildString {
        var index = 0
        while (index < value.length) {
            if (value[index] == '\\' && index + 1 < value.length) {
                when (val next = value[index + 1]) {
                    'n' -> append('\n')
                    'r' -> append('\r')
                    't' -> append('\t')
                    else -> append(next)
                }
                index += 2
            } else {
                append(value[index])
                index++
            }
        }
    }

    private fun encodePackedIndex(value: Int, radix: Int): String {
        if (value == 0) return "0"
        var remaining = value
        val encoded = StringBuilder()
        while (remaining > 0) {
            encoded.insert(0, PACKED_ALPHABET[remaining % radix])
            remaining /= radix
        }
        return encoded.toString()
    }

    private companion object {
        private const val PACKED_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        private val PACKED_SCRIPT = Regex(
            """eval\(function\(p,a,c,k,e,[a-z]\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
    }
}
