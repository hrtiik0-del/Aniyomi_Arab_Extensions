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
import extensions.utils.post
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.FormBody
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
    private val streamRegex = Regex("""https?://[^\\s\"'<>\\\\]+?(?:\\.(?:m3u8|mp4)\\b|\\bmaster\\.txt\\b)[^\\s\"'<>\\\\]*""", RegexOption.IGNORE_CASE)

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
            val link = absolute(url, referer)
            if (!link.startsWith("http") || depth > 4 || !visited.add(link)) return
            if (streamRegex.containsMatchIn(link)) {
                found.putIfAbsent(link, Video(videoUrl = link, videoTitle = title, resolution = quality ?: Regex("""(2160|1440|1080|720|480|360)""").find(link)?.value?.toIntOrNull(), headers = requestHeaders.newBuilder().set("Referer", referer).build()))
                return
            }
            val host = runCatching { link.toHttpUrl().host.lowercase() }.getOrDefault("")
            if (host.contains("megamax") || host.contains("share4max")) {
                val mirrors = inertiaMirrorLinks(link, referer)
                for (mirror in mirrors) scan(mirror, link, title, quality, depth + 1)
                if (mirrors.isNotEmpty()) return
            }
            val result = playerBody(link, referer) ?: return
            val html = result.first
            val finalUrl = result.second
            val expanded = unpackPackedJs(html).orEmpty()
            val content = (html + "\n" + expanded).replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
            streamRegex.findAll(content).forEach { match ->
                val media = match.value.trimEnd(')', ';', ',')
                found.putIfAbsent(media, Video(videoUrl = media, videoTitle = title, resolution = quality ?: Regex("""(2160|1440|1080|720|480|360)""").find(media)?.value?.toIntOrNull(), headers = requestHeaders.newBuilder().set("Referer", finalUrl).build()))
            }
            val player = Jsoup.parse(html, finalUrl)
            player.select("video[src], video source[src], source[src]").forEach { source ->
                val media = source.attr("abs:src").ifBlank { absolute(source.attr("src"), finalUrl) }
                if (streamRegex.containsMatchIn(media)) found.putIfAbsent(media, Video(videoUrl = media, videoTitle = title, resolution = quality, headers = requestHeaders.newBuilder().set("Referer", finalUrl).build()))
            }
            player.select("iframe[src], iframe[data-src]").forEach { frame ->
                val child = frame.attr("abs:src").ifBlank { absolute(frame.attr("data-src"), finalUrl) }
                if (child.startsWith("http") && !child.contains("google", true) && !child.contains("doubleclick", true) && !child.contains("googlesyndication", true)) {
                    scan(child, finalUrl, title, quality, depth + 1)
                }
            }
        }

        val episodeId = Regex("""postid-(\d+)""").find(doc.body().className())?.groupValues?.get(1)
            ?: Regex("""postid-(\d+)""").find(doc.html())?.groupValues?.get(1)
            ?: return emptyList()
        val endpoint = episodeUrl.toHttpUrl().newBuilder().addQueryParameter("a4sl_media", "1").build()
        for (row in doc.select("#episode-servers li[data-watch]")) {
            val serverId = row.attr("data-watch").trim()
            if (serverId.isBlank()) continue
            val serverName = row.selectFirst(".watch-server-name, .server-name, .server")?.text()?.trim()?.ifBlank { null }
                ?: row.selectFirst("a[aria-label]")?.attr("aria-label")?.trim()?.ifBlank { null }
                ?: row.text().trim().ifBlank { "Server" }
            val qualityText = row.selectFirst(".quality")?.text()?.trim().orEmpty()
            val quality = Regex("""(2160|1440|1080|720|480|360)""").find(qualityText)?.value?.toIntOrNull()
            val title = if (qualityText.isNotBlank()) "$serverName ($qualityText)" else serverName
            val form = FormBody.Builder().add("ep", episodeId).add("kind", "watch").add("id", serverId).build()
            val headers = requestHeaders.newBuilder().set("Referer", episodeUrl).set("Origin", baseUrl)
                .set("X-Requested-With", "XMLHttpRequest").set("Accept", "application/json").build()
            try {
                client.post(endpoint, headers, form, ensureSuccess = false).use { response ->
                    if (!response.isSuccessful) return@use
                    val payload = response.body.string()
                    val playUrl = runCatching {
                        kotlinx.serialization.json.Json.parseToJsonElement(payload).jsonObject["play"]?.jsonPrimitive?.contentOrNull
                    }.getOrNull().orEmpty()
                    if (playUrl.startsWith("http")) scan(playUrl, episodeUrl, title, quality, 0)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Continue to the next server if this one is unavailable.
            }
        }
        return found.values.toList()
    }

    private suspend fun playerBody(url: String, referer: String): Pair<String, String>? = try {
        val headers = requestHeaders.newBuilder().set("Referer", referer).build()
        client.get(url, headers, ensureSuccess = false).use { response ->
            if (response.isSuccessful) response.body.string() to response.request.url.toString() else null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private fun parseMirrorLinks(payload: String): List<String> = runCatching {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(payload).jsonObject
        val props = root["props"]?.jsonObject ?: root
        val streams = props["streams"]?.jsonObject ?: return@runCatching emptyList()
        val data = streams["data"]?.jsonArray ?: return@runCatching emptyList()
        data.flatMap { item ->
            item.jsonObject["mirrors"]?.jsonArray?.mapNotNull { mirror ->
                mirror.jsonObject["link"]?.jsonPrimitive?.contentOrNull?.let { value ->
                    when {
                        value.startsWith("//") -> "https:$value"
                        value.startsWith("http://") || value.startsWith("https://") -> value
                        else -> null
                    }
                }
            } ?: emptyList()
        }.distinct()
    }.getOrDefault(emptyList())

    private suspend fun inertiaMirrorLinks(url: String, referer: String): List<String> {
        val first = playerBody(url, referer) ?: return emptyList()

        // MegaMax /iframe/{id} returns the Inertia page payload as JSON directly.
        // Older /embed/{id} pages may return HTML with an app page/version instead.
        val directLinks = parseMirrorLinks(first.first)
        if (directLinks.isNotEmpty()) return directLinks

        val script = Jsoup.parse(first.first, first.second).selectFirst("script[data-page=app]")
            ?.let { it.data().ifBlank { it.html() } }?.takeIf { it.isNotBlank() } ?: return emptyList()
        val version = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(script).jsonObject["version"]?.jsonPrimitive?.contentOrNull
        }.getOrNull() ?: return emptyList()
        val headers = requestHeaders.newBuilder().set("Referer", referer).set("X-Inertia", "true")
            .set("X-Inertia-Partial-Component", "files/mirror/video").set("X-Inertia-Partial-Data", "streams")
            .set("X-Inertia-Version", version).set("X-Requested-With", "XMLHttpRequest")
            .set("Accept", "application/json, text/plain, */*").build()
        val payload = try {
            client.get(url, headers, ensureSuccess = false).use { response ->
                if (response.isSuccessful) response.body.string() else return emptyList()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return emptyList()
        }
        return parseMirrorLinks(payload)
    }

    private fun unpackPackedJs(html: String): String? {
        val match = PACKED_JS.find(html) ?: return null
        val payload = unescapeJs(match.groupValues[1])
        val radix = match.groupValues[2].toIntOrNull() ?: return null
        val count = match.groupValues[3].toIntOrNull() ?: return null
        val words = match.groupValues[4].split('|')
        var result = payload
        for (index in count - 1 downTo 0) {
            val word = words.getOrNull(index)?.takeIf { it.isNotEmpty() } ?: continue
            val encoded = encodeBase(index, radix)
            result = result.replace(Regex("\\b" + Regex.escape(encoded) + "\\b")) { word }
        }
        return result
    }

    private fun unescapeJs(value: String): String = buildString {
        var i = 0
        while (i < value.length) {
            if (value[i] == '\\' && i + 1 < value.length) {
                append(when (value[i + 1]) {
                    'n' -> '\n'
                    'r' -> '\r'
                    't' -> '\t'
                    'b' -> '\b'
                    'f' -> '\u000C'
                    else -> value[i + 1]
                })
                i += 2
            } else {
                append(value[i])
                i++
            }
        }
    }

    private fun encodeBase(value: Int, radix: Int): String {
        if (value == 0) return "0"
        var rest = value
        val out = StringBuilder()
        while (rest > 0) {
            out.insert(0, BASE62[rest % radix])
            rest /= radix
        }
        return out.toString()
    }

    private companion object {
        private const val BASE62 = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        private val PACKED_JS = Regex(
            """eval\(function\(p,a,c,k,e,[a-z]\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL,
        )
    }
}
