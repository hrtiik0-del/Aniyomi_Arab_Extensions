package eu.kanade.tachiyomi.animeextension.ar.animeslayer

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import extensions.utils.get
import extensions.utils.parseAs
import extensions.utils.post
import extensions.utils.toJsonBody
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URLEncoder

class AnimeSlayer : Source() {

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit

    // ============================ Properties ==============================

    override val name = "AnimeSlayer"

    override val lang = "ar"

    override val baseUrl = "https://anslayer.com"

    override val supportsLatest = true

    private val api = "$baseUrl/anime/public"

    private val ua = "okhttp/5.3.2"

    private val apiHeaders get() = Headers.headersOf(
        "client-id",
        "android-app2",
        "client-secret",
        "7befba6263cc14c90d2f1d6da2c5cf9b251bfbbd",
        "User-Agent",
        ua,
        "Accept",
        "application/*+json",
    )

    // =============================== Json ================================

    private fun JsonObject.str(vararg keys: String): String? {
        for (k in keys) {
            val v = this[k] as? JsonPrimitive ?: continue
            val c = v.contentOrNull ?: continue
            if (c.isNotBlank() && c != "null") return c
        }
        return null
    }

    private fun JsonObject.int(key: String): Int? = str(key)?.toDoubleOrNull()?.toInt()

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.arr(key: String): List<JsonObject> = ((this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }) ?: emptyList()

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")

    // =============================== Network ==============================

    private suspend fun apiGet(path: String, params: Map<String, String> = emptyMap()): JsonObject? = try {
        val url = buildString {
            append("$api/$path")
            if (params.isNotEmpty()) {
                append("?")
                append(params.entries.joinToString("&") { (k, v) -> "$k=${encode(v)}" })
            }
        }
        client.get(url.toHttpUrl(), apiHeaders).parseAs<JsonObject>()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    // =============================== Cards ================================

    private fun JsonObject.toSAnime(): SAnime? {
        val id = str("anime_id") ?: return null
        val title = str("anime_name") ?: return null
        return SAnime.create().apply {
            url = id
            this.title = title
            thumbnail_url = str("anime_cover_image_url")
        }
    }

    // ============================== Popular ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = browse("anime_list", page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browse("latest_updated_episode_new", page)

    // =============================== Search ===============================

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val q = query.trim()
        if (q.isEmpty()) return getPopularAnime(page)

        val offset = (page - 1) * 30
        val listJson = """{"_offset":$offset,"_limit":30,"_order_by":"latest_first","list_type":"filter","anime_name":"$q","just_info":"Yes"}"""
        val j = apiGet("animes/get-published-animes", mapOf("json" to listJson))
            ?: return AnimesPage(emptyList(), false)
        val items = j.obj("response")?.arr("data")?.mapNotNull { it.toSAnime() } ?: emptyList()
        return AnimesPage(items, items.size >= 30)
    }

    private suspend fun browse(listType: String, page: Int): AnimesPage {
        val offset = (page - 1) * 30
        val listJson =
            """{"_offset":$offset,"_limit":30,"_order_by":"latest_first","list_type":"$listType","just_info":"Yes"}"""
        val j = apiGet("animes/get-published-animes", mapOf("json" to listJson))
            ?: return AnimesPage(emptyList(), false)
        val items = j.obj("response")?.arr("data")?.mapNotNull { it.toSAnime() } ?: emptyList()
        return AnimesPage(items, items.size >= 30)
    }

    // ============================== Details ===============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val j = apiGet(
            "anime/get-anime-details",
            mapOf("anime_id" to anime.url, "fetch_episodes" to "Yes", "more_info" to "No"),
        )?.obj("response") ?: throw Exception("AnimeSlayer: not found")

        return anime.apply {
            title = j.str("anime_name") ?: title
            description = j.str("anime_description")
            genre = j.str("anime_genres")?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }?.joinToString(", ")
            thumbnail_url = j.str("anime_cover_image_url") ?: thumbnail_url
            status = when (j.str("anime_status")) {
                "Finished Airing" -> SAnime.COMPLETED
                "Currently Airing" -> SAnime.ONGOING
                else -> SAnime.UNKNOWN
            }
        }
    }

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val j = apiGet(
            "anime/get-anime-details",
            mapOf("anime_id" to anime.url, "fetch_episodes" to "Yes", "more_info" to "No"),
        )?.obj("response") ?: return emptyList()

        val epList = j.obj("episodes")?.arr("data") ?: emptyList()
        return epList.mapIndexedNotNull { index, e ->
            val epNum = e.int("episode_number") ?: (index + 1)
            val fwParam = resolveFwParam(e) ?: return@mapIndexedNotNull null

            SEpisode.create().apply {
                // The official resolver accepts the episode token, not the raw server list.
                url = fwParam
                name = e.str("episode_name") ?: "الحلقة $epNum"
                episode_number = epNum.toFloat()
            }
        }
    }

    // =============================== Videos ===============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val token = episode.url.trim()
        if (token.isBlank()) return emptyList()
        val encoded = encode(token)
        val resolverUrls = listOf(
            "$baseUrl/la/public/api/f?n=$encoded",
            "https://a-reslayer.com/la/public/api/f?n=$encoded",
        )
        for (resolverUrl in resolverUrls) {
            val links = try {
                client.get(resolverUrl.toHttpUrl(), apiHeaders).use { response ->
                    parseResolverLinks(response.body.string())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            if (links.isNotEmpty()) return links.toHosters()
        }

        // Match the provider's secondary POST resolver when both GET endpoints return no links.
        val postLinks = try {
            val form = FormBody.Builder()
                .add("n", token)
                .add("inf", "")
                .build()
            client.post("$baseUrl/la/public/api/fw", apiHeaders, form).use { response ->
                parseResolverLinks(response.body.string())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
        return postLinks.toHosters()
    }

    private fun List<String>.toHosters(): List<Hoster> =
        distinct().mapIndexed { index, url ->
            Hoster(hosterUrl = url, hosterName = "سيرفر ${index + 1}")
        }

    private fun parseResolverLinks(body: String): List<String> {
        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(body)
        return (parsed as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.filter { it.startsWith("http://") || it.startsWith("https://") }
            .orEmpty()
    }

    private fun resolveFwParam(episode: JsonObject): String? {
        val urls = episode.arr("episode_urls")
        var cdnFallback: String? = null
        for (server in urls) {
            val link = server.str("episode_url")?.replace("\\/", "/") ?: continue
            Regex("[?&]n=([^&]+)").find(link)?.groupValues?.get(1)?.let {
                return decodeQueryValue(it).replace("\\/", "/")
            }
            if (cdnFallback == null) {
                val slug = Regex("[?&]f=([^&]+)").find(link)?.groupValues?.get(1)?.let(::decodeQueryValue)
                val ep = Regex("[?&]e=([^&]+)").find(link)?.groupValues?.get(1)?.let(::decodeQueryValue)
                if (slug != null && ep != null) cdnFallback = "$slug\\$ep"
            }
        }
        return cdnFallback
    }

    private fun decodeQueryValue(value: String): String =
        runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val pageUrl = hoster.hosterUrl.trim()
        if (pageUrl.isBlank()) return emptyList()

        val videos = mutableListOf<Video>()
        val candidates = linkedSetOf<String>()
        if (isDirectMedia(pageUrl)) {
            candidates += pageUrl
        } else {
            val body = try {
                client.get(
                    pageUrl.toHttpUrl(),
                    Headers.headersOf(
                        "User-Agent", browserUa,
                        "Accept", "text/html,application/json,*/*",
                        "Referer", baseUrl,
                    ),
                ).use { it.body.string() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                ""
            }

            candidates += parseResolverLinks(body)
            candidates += extractEmbeddedMedia(body)

            // A number of AnimeSlayer mirrors return an HTML player page, not JSON.
            val iframeUrls = Regex("""(?i)<iframe[^>]+src=["']([^"']+)["']""")
                .findAll(body)
                .map { it.groupValues[1] }
                .filter { it.startsWith("http://") || it.startsWith("https://") }
                .take(3)
            for (iframe in iframeUrls) {
                try {
                    val iframeBody = client.get(
                        iframe.toHttpUrl(),
                        Headers.headersOf("User-Agent", browserUa, "Referer", pageUrl),
                    ).use { it.body.string() }
                    candidates += extractEmbeddedMedia(iframeBody)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // Continue with the other mirrors.
                }
            }
        }

        for (url in candidates.distinct()) {
            when {
                url.contains("mediafire.com") ->
                    resolveMediafire(url, hoster.hosterName)?.let(videos::add)
                url.contains("playmate.to") ->
                    resolvePlaymate(url, hoster.hosterName)?.let(videos::add)
                isDirectMedia(url) ->
                    videos += Video(
                        videoUrl = url,
                        videoTitle = hoster.hosterName,
                        headers = Headers.headersOf("User-Agent", browserUa, "Referer", pageUrl),
                    )
            }
        }
        return videos.distinctBy { it.videoUrl }
    }

    private val browserUa =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private fun isDirectMedia(url: String): Boolean =
        url.substringBefore("?").substringBefore("#").matches(Regex("(?i).*\\.(mp4|m3u8|mkv|webm)$"))

    private fun extractEmbeddedMedia(body: String): List<String> {
        val normalized = body
            .replace("\\\\/", "/")
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .replace("\\u0026", "&")
        val pages = listOfNotNull(normalized, decodePacker(normalized))
        val found = linkedSetOf<String>()
        for (page in pages) {
            val mediaRegex = Regex("""https?://[^"'<>\\s\\\\]+?\\.(?:m3u8|mp4|mkv|webm)(?:\\?[^"'<>\\s\\\\]*)?""", RegexOption.IGNORE_CASE)
            mediaRegex.findAll(page).forEach { found += it.value.trimEnd(')', ';', ',') }
            Regex("""(?i)(?:file|src)\\s*:\\s*["']([^"']+)["']""")
                .findAll(page)
                .forEach { match ->
                    val value = match.groupValues[1].replace("\\\\/", "/").trim()
                    if (value.startsWith("http") && isDirectMedia(value)) found += value
                }
            // Some AnimeSlayer players split the media host and path.
            Regex("""src:\\s*["']([^,"']+),([^"']+)["']""").findAll(page).forEach { m ->
                val host = m.groupValues[1].replace("\\\\/", "/")
                val path = m.groupValues[2].replace("\\\\/", "/")
                if (host.startsWith("http")) found += host.trimEnd('/') + "/" + path.trim('/') + "/index-v1-a1.m3u8"
            }
        }
        return found.toList()
    }

    // Decode the common Dean Edwards P.A.C.K.E.R. player payload used by AnimeSlayer mirrors.
    private fun decodePacker(html: String): String? {
        val start = html.indexOf("function(p,a,c,k,e,d)")
        if (start < 0) return null
        val tail = html.substring(start)
        val matcher = Regex(
            """\\((['"])(.*?)\\1,\\s*(\\d+),(\\d+),\\s*['"]([^'"]*)['"]\\.split\\(['"]\\|['"]\\)""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(tail) ?: return null
        val payload = matcher.groupValues[2]
        val radix = matcher.groupValues[3].toIntOrNull() ?: return null
        val count = matcher.groupValues[4].toIntOrNull() ?: return null
        val keys = matcher.groupValues[5].split("|")
        if (payload.isEmpty() || radix !in 2..36 || count < 1 || count > 10000) return null
        var output = payload
        for (i in (count - 1) downTo 0) {
            val key = keys.getOrNull(i) ?: continue
            val symbol = packerSymbol(i, radix)
            output = Regex("\\b" + Regex.escape(symbol) + "\\b").replace(output) { key }
        }
        return output
    }

    private fun packerSymbol(value: Int, radix: Int): String {
        if (value < radix) return Integer.toString(value, radix)
        return packerSymbol(value / radix, radix) + Integer.toString(value % radix, radix)
    }

    private suspend fun resolveMediafire(url: String, label: String): Video? {
        return try {
            val html = client.get(url.toHttpUrl(), Headers.headersOf("User-Agent", "Mozilla/5.0")).body.string()
            val dl = Regex("href=\"(https://download[^\"]+)\"").find(html)?.groupValues?.get(1)
                ?: return null
            Video(
                videoUrl = dl,
                videoTitle = "Mediafire $label",
                headers = Headers.headersOf(
                    "User-Agent",
                    "Mozilla/5.0",
                    "Referer",
                    "https://www.mediafire.com/",
                ),
            )
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun resolvePlaymate(url: String, label: String): Video? {
        return try {
            val id = url.substringAfterLast("/").substringBefore("?")
            val body = kotlinx.serialization.json.buildJsonObject {
                put("c", kotlinx.serialization.json.JsonPrimitive(id))
                put("d", kotlinx.serialization.json.JsonPrimitive("web"))
            }
            val r = client.post(
                "https://playmate.to/api/s".toHttpUrl(),
                Headers.headersOf(
                    "User-Agent",
                    ua,
                    "Referer",
                    "https://playmate.to/",
                    "Content-Type",
                    "application/json",
                ),
                body.toString().toJsonBody(),
            ).parseAs<JsonObject>()
            val sx = r.str("sx") ?: return null
            Video(
                videoUrl = sx,
                videoTitle = "Playmate $label",
                headers = Headers.headersOf("User-Agent", ua, "Referer", "https://playmate.to/"),
            )
        } catch (_: Throwable) {
            null
        }
    }
}
