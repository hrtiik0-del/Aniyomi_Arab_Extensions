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
        "application/json, text/plain, */*",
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
            val targets = resolveFwTargets(e)
            if (targets.isEmpty()) return@mapIndexedNotNull null

            SEpisode.create().apply {
                // Keep every server token; selecting only the first entry can discard the working backup.
                url = kotlinx.serialization.json.buildJsonArray {
                    targets.forEach { target ->
                        add(kotlinx.serialization.json.buildJsonObject {
                            put("token", JsonPrimitive(target.first))
                            put("name", JsonPrimitive(target.second))
                            put("backup", JsonPrimitive(target.third))
                        })
                    }
                }.toString()
                name = e.str("episode_name") ?: "الحلقة $epNum"
                episode_number = epNum.toFloat()
            }
        }
    }

    // =============================== Videos ===============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val raw = episode.url.trim()
        if (raw.isBlank()) return emptyList()

        // New episode URLs contain every candidate; keep compatibility with old saved episodes.
        val targets = runCatching {
            (kotlinx.serialization.json.Json.parseToJsonElement(raw) as? JsonArray)
                ?.mapNotNull { item ->
                    val obj = item as? JsonObject ?: return@mapNotNull null
                    val token = obj.str("token") ?: return@mapNotNull null
                    Triple(token, obj.str("name") ?: "AnimeSlayer",
                        obj.str("backup")?.equals("true", ignoreCase = true) == true)
                }
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: listOf(Triple(raw, "AnimeSlayer", false))

        val result = mutableListOf<Hoster>()
        for ((token, serverName, isBackup) in targets.sortedByDescending { it.third }) {
            val encoded = encode(token)
            val resolverUrls = listOf(
                "$baseUrl/la/public/api/f?n=$encoded",
                "https://a-reslayer.com/la/public/api/f?n=$encoded",
            )
            var links = emptyList<String>()
            for (resolverUrl in resolverUrls) {
                links = try {
                    client.get(resolverUrl.toHttpUrl(), apiHeaders).use { response ->
                        parseResolverLinks(response.body.string())
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList()
                }
                if (links.isNotEmpty()) break
            }

            if (links.isEmpty()) {
                links = try {
                    val form = FormBody.Builder().add("n", token).add("inf", "").build()
                    client.post("$baseUrl/la/public/api/fw", apiHeaders, form).use { response ->
                        parseResolverLinks(response.body.string())
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList()
                }
            }

            val label = when {
                isBackup -> "السيرفر الاحتياطي"
                serverName != "AnimeSlayer" -> serverName
                else -> "سيرفر ${result.size + 1}"
            }
            // Preserve every host returned by AnimeSlayer's resolver.
            links.distinct().forEach { link ->
                val hostLabel = when {
                    link.contains("streamtape", ignoreCase = true) -> "StreamTape"
                    link.contains("streamwish", ignoreCase = true) -> "StreamWish"
                    link.contains("dood", ignoreCase = true) -> "DoodStream"
                    link.contains("voe", ignoreCase = true) -> "Voe"
                    link.contains("ok.ru", ignoreCase = true) -> "OK.ru"
                    link.contains("mediafire", ignoreCase = true) -> "MediaFire"
                    link.contains("playmate", ignoreCase = true) -> "Playmate"
                    else -> runCatching { java.net.URI(link).host?.removePrefix("www.") }
                        .getOrNull()?.takeIf { it.isNotBlank() } ?: label
                }
                result += Hoster(hosterUrl = link, hosterName = hostLabel)
            }
        }
        return result.distinctBy { it.hosterUrl }
    }

    private fun List<String>.toHosters(): List<Hoster> =
        distinct().mapIndexed { index, url ->
            Hoster(hosterUrl = url, hosterName = "سيرفر ${index + 1}")
        }

    private fun parseResolverLinks(body: String): List<String> {
        if (body.isBlank()) return emptyList()
        val parsed = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(body) }.getOrNull()
        val values = when (parsed) {
            is JsonArray -> parsed.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonObject -> {
                val keys = listOf("data", "links", "urls", "servers", "result")
                keys.firstNotNullOfOrNull { key ->
                    when (val value = parsed[key]) {
                        is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        is JsonObject -> value.values.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        else -> null
                    }
                }.orEmpty()
            }
            else -> emptyList()
        }
        val normalized = values.map { it.replace("\\\\/", "/").trim() }
            .filter { it.startsWith("http://") || it.startsWith("https://") }
        if (normalized.isNotEmpty()) return normalized.distinct()

        // Some resolver mirrors return a plain-text/HTML response containing URLs.
        return Regex("""https?://[^\s"'<>\\]+""", RegexOption.IGNORE_CASE)
            .findAll(body.replace("\\\\/", "/").replace("&amp;", "&"))
            .map { it.value.trimEnd(')', ']', '}', ',', ';') }
            .distinct()
            .toList()
    }

    private fun resolveFwTargets(episode: JsonObject): List<Triple<String, String, Boolean>> {
        return episode.arr("episode_urls").mapNotNull { server ->
            val link = server.str("episode_url")?.replace("\\/", "/") ?: return@mapNotNull null
            val token = Regex("[?&]n=([^&]+)").find(link)?.groupValues?.get(1)
                ?.let(::decodeQueryValue)?.replace("\\/", "/")
                ?: run {
                    val slug = Regex("[?&]f=([^&]+)").find(link)?.groupValues?.get(1)?.let(::decodeQueryValue)
                    val ep = Regex("[?&]e=([^&]+)").find(link)?.groupValues?.get(1)?.let(::decodeQueryValue)
                    if (slug != null && ep != null) "$slug\\$ep" else null
                } ?: return@mapNotNull null
            val name = server.str("server_name", "server", "name") ?: "AnimeSlayer"
            val backup = server.str("isBackup", "is_backup")?.equals("true", ignoreCase = true) == true
            Triple(token, name, backup)
        }.distinctBy { it.first }.sortedByDescending { it.third }
    }

    private fun decodeQueryValue(value: String): String =
        runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val pageUrl = hoster.hosterUrl.trim()
        if (pageUrl.isBlank()) return emptyList()

        // StreamTape pages need their own token resolver; scanning the HTML for
        // .m3u8/.mp4 alone misses the final get_video URL.
        if (pageUrl.contains("streamtape", ignoreCase = true)) {
            resolveStreamTape(pageUrl, hoster.hosterName)?.let { return listOf(it) }
        }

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
                .mapNotNull { match ->
                    val raw = match.groupValues[1].replace("&amp;", "&").trim()
                    runCatching { pageUrl.toHttpUrl().resolve(raw)?.toString() }.getOrNull()
                }
                .distinct()
                .take(5)
            for (iframe in iframeUrls) {
                try {
                    val iframeBody = client.get(
                        iframe.toHttpUrl(),
                        Headers.headersOf("User-Agent", browserUa, "Referer", pageUrl),
                    ).use { it.body.string() }
                    candidates += extractEmbeddedMedia(iframeBody)
                    // Some providers wrap the actual player in one more iframe.
                    val nested = Regex("""(?i)<iframe[^>]+src=["']([^"']+)["']""")
                        .findAll(iframeBody)
                        .mapNotNull { match ->
                            runCatching {
                                iframe.toHttpUrl().resolve(match.groupValues[1].replace("&amp;", "&"))?.toString()
                            }.getOrNull()
                        }
                        .distinct()
                        .take(2)
                    for (nestedUrl in nested) {
                        val nestedBody = client.get(
                            nestedUrl.toHttpUrl(),
                            Headers.headersOf("User-Agent", browserUa, "Referer", iframe),
                        ).use { it.body.string() }
                        candidates += extractEmbeddedMedia(nestedBody)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // Continue with the other mirrors.
                }
            }
        }

        for (url in candidates.distinct()) {
            when {
                url.contains("streamtape", ignoreCase = true) ->
                    resolveStreamTape(url, hoster.hosterName)?.let(videos::add)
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
            val mediaRegex = Regex("""https?://[^"'<> \s\\]+?\.(?:m3u8|mp4|mkv|webm)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
            mediaRegex.findAll(page).forEach { found += it.value.trimEnd(')', ';', ',') }
            Regex("""(?i)(?:file|src)\s*:\s*["']([^"']+)["']""")
                .findAll(page)
                .forEach { match ->
                    val value = match.groupValues[1].replace("\\\\/", "/").trim()
                    if (value.startsWith("http") && isDirectMedia(value)) found += value
                }
            Regex("""src:\s*["']([^,"']+),([^"']+)["']""").findAll(page).forEach { m ->
                val host = m.groupValues[1].replace("\\\\/", "/")
                val path = m.groupValues[2].replace("\\\\/", "/")
                if (host.startsWith("http")) found += host.trimEnd('/') + "/" + path.trim('/') + "/index-v1-a1.m3u8"
            }
        }
        return found.toList()
    }

    private fun decodePacker(html: String): String? {
        val start = html.indexOf("function(p,a,c,k,e,d)")
        if (start < 0) return null
        val matcher = Regex(
            """\((['"])(.*?)\1,\s*(\d+),(\d+),\s*['"]([^'"]*)['"]\.split\(['"]\|['"]\)""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(html.substring(start)) ?: return null
        val payload = matcher.groupValues[2]
        val radix = matcher.groupValues[3].toIntOrNull() ?: return null
        val count = matcher.groupValues[4].toIntOrNull() ?: return null
        val keys = matcher.groupValues[5].split("|")
        if (payload.isEmpty() || radix !in 2..36 || count !in 1..10000) return null
        var output = payload
        for (i in (count - 1) downTo 0) {
            val key = keys.getOrNull(i) ?: continue
            output = Regex("\\b" + Regex.escape(packerSymbol(i, radix)) + "\\b").replace(output) { key }
        }
        return output
    }

    private fun packerSymbol(value: Int, radix: Int): String {
        if (value < radix) return Integer.toString(value, radix)
        return packerSymbol(value / radix, radix) + Integer.toString(value % radix, radix)
    }

    /**
     * StreamTape keeps the final media path and token in separate HTML elements.
     * Mirror the working extraction flow used by the AnimeSlayer Cloudstream provider.
     */
    private suspend fun resolveStreamTape(url: String, label: String): Video? {
        return try {
            val host = java.net.URI(url).host?.removePrefix("www.") ?: return null
            val id = url.trimEnd('/').substringAfterLast('/').substringBefore('?')
            if (id.isBlank()) return null

            val page = client.get(
                "https://$host/v/$id".toHttpUrl(),
                Headers.headersOf("User-Agent", browserUa, "Referer", "https://$host/"),
            ).use { it.body.string() }

            val norobot = Regex(
                """document\.getElementById\(['"]norobotlink['"]\)\.innerHTML\s*=\s*(.*?);""",
                RegexOption.DOT_MATCHES_ALL,
            ).find(page)?.groupValues?.get(1) ?: return null
            val token = Regex("""token=([^&'"]+)""").find(norobot)?.groupValues?.get(1) ?: return null
            val hidden = Regex("""<div id=["']ideoooolink["'][^>]*>(.*?)</div>""", RegexOption.DOT_MATCHES_ALL)
                .find(page)?.groupValues?.get(1) ?: return null

            val path = "/" + hidden.replace("\\/", "/").substringAfter(host, "").trimStart('/')
            if (path == "/") return null
            val mediaUrl = "https://$host$path&token=$token&dl=1"
            Video(
                videoUrl = mediaUrl,
                videoTitle = "StreamTape $label",
                headers = Headers.headersOf(
                    "User-Agent", browserUa,
                    "Referer", "https://$host/",
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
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
