package eu.kanade.tachiyomi.animeextension.ar.ohlive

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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URLEncoder

class OhLive : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit
    override val name = "OhLIVE"
    override val lang = "ar"
    override val baseUrl = "https://mob.ytvplus.buzz/ytvplus"
    override val supportsLatest = true

    private val mirror = "https://ytv-42qp.onrender.com/ytvplus"
    private val featured = setOf("hot_now", "bein_sport", "shahid", "alwan", "arabic_sport")
    @Volatile private var activeBase = baseUrl
    private val requestHeaders = Headers.headersOf("User-Agent", "okhttp/5.1.0")

    private fun JsonElement?.field(key: String): JsonElement? = (this as? JsonObject)?.get(key)

    private fun JsonElement?.str(vararg keys: String): String? {
        var value = this ?: return null
        for (key in keys) value = value.field(key) ?: return null
        return value.jsonPrimitive.contentOrNull
    }

    private fun parseArray(body: String): List<JsonElement> =
        runCatching { Json.parseToJsonElement(body).jsonArray.toList() }.getOrDefault(emptyList())

    private suspend fun fetch(path: String): String? {
        val bases = listOf(activeBase, baseUrl, mirror).distinct()
        for (base in bases) {
            try {
                val response = client.get((base + path).toHttpUrl(), requestHeaders, ensureSuccess = false)
                if (response.isSuccessful) {
                    val body = response.body.string()
                    if (body.isNotBlank()) {
                        activeBase = base
                        return body
                    }
                } else response.close()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        return null
    }

    private data class Channel(val id: String, val title: String, val poster: String?)

    private fun channel(item: JsonElement): Channel? {
        val id = item.str("id_live") ?: return null
        val title = item.str("name")?.takeIf { it.isNotBlank() } ?: id
        val poster = item.str("img_url")?.let {
            if (it.startsWith("http://logo.twoapistack.work/")) it.replaceFirst("http://", "https://") else it
        }
        return Channel(id, title, poster)
    }

    private fun toAnime(channel: Channel): SAnime = SAnime.create().apply {
        url = channel.id
        title = channel.title
        thumbnail_url = channel.poster
    }

    private suspend fun topics(): List<JsonElement> =
        fetch("/get-all-topics")?.let(::parseArray).orEmpty()

    private suspend fun channels(topicId: String): List<Channel> {
        val body = fetch("/channels?topic=${URLEncoder.encode(topicId, "UTF-8")}") ?: return emptyList()
        return parseArray(body).mapNotNull(::channel)
    }

    private suspend fun allChannels(): List<Channel> {
        val output = linkedMapOf<String, Channel>()
        topics().forEach { topic ->
            val id = topic.str("id_topic") ?: return@forEach
            channels(id).forEach { output.putIfAbsent(it.id, it) }
        }
        return output.values.toList()
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val output = linkedMapOf<String, Channel>()
        topics().filter { it.str("id_topic") in featured }.forEach { topic ->
            val id = topic.str("id_topic") ?: return@forEach
            channels(id).forEach { output.putIfAbsent(it.id, it) }
        }
        return AnimesPage(output.values.map(::toAnime), false)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        return AnimesPage(allChannels().map(::toAnime), false)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        if (page > 1 || query.isBlank()) return AnimesPage(emptyList(), false)
        val body = fetch("/search?q=${URLEncoder.encode(query.trim(), "UTF-8")}") ?: return AnimesPage(emptyList(), false)
        return AnimesPage(parseArray(body).mapNotNull(::channel).map(::toAnime), false)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime = anime.apply {
        description = "قناة بث مباشر — ${anime.title}"
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> =
        listOf(SEpisode.create().apply {
            url = anime.url
            name = "مشاهدة مباشرة"
            episode_number = 1f
            preview_url = anime.thumbnail_url
        })

    private data class Stream(val label: String, val url: String, val headers: Map<String, String>, val mediaType: String?)

    private fun streamInfo(raw: JsonElement?, label: String): Stream? {
        if (raw == null) return null
        val info = if (raw is JsonObject) raw else {
            val text = raw.jsonPrimitive.contentOrNull ?: return null
            if (text.trim().startsWith("{")) runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: return null
            else buildJsonObject { put("url", text) }
        }
        val url = (info["url"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            .let { if (it.startsWith("//")) "https:$it" else it }
        if (!url.startsWith("http://") && !url.startsWith("https://")) return null
        val headers = linkedMapOf<String, String>()
        (info["headers"] as? JsonObject)?.forEach { (key, value) ->
            (value as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.let { headers[key] = it }
        }
        val agent = (info["agent"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
        if (headers.keys.none { it.equals("User-Agent", true) } && !agent.isNullOrBlank() && agent != "advanced") {
            headers["User-Agent"] = agent
        }
        headers.keys.removeAll { it.lowercase() in setOf("host", "connection", "accept-encoding", "range") }
        return Stream(label, url, headers, (info["mediatype"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull)
    }

    private suspend fun fetchStreams(id: String): List<Stream> {
        val encoded = URLEncoder.encode(id, "UTF-8")
        val directBody = fetch("/stream?id_live=$encoded")
        val direct = directBody?.let(::parseArray).orEmpty().mapNotNull { item ->
            val label = item.str("name") ?: item.str("data", "name") ?: "سيرفر"
            streamInfo(item.field("data")?.let { data ->
                val raw = data.field("url")
                if (raw == null) null else {
                    val text = raw.jsonPrimitive.contentOrNull ?: return@let raw
                    if (text.trim().startsWith("{")) runCatching { Json.parseToJsonElement(text) }.getOrNull() else raw
                }
            }, label)
        }
        if (direct.isNotEmpty()) return direct

        val fallback = fetch("/live_id/$encoded") ?: return emptyList()
        val root = runCatching { Json.parseToJsonElement(fallback) }.getOrNull() ?: return emptyList()

        // Some API mirrors return the fallback response as an array, just like /stream.
        if (root is JsonArray) {
            val parsed = root.mapNotNull { item ->
                val data = item.field("data") ?: item
                val raw = data.field("url") ?: data
                val label = item.str("name") ?: data.str("name") ?: "سيرفر"
                streamInfo(raw, label)
            }
            if (parsed.isNotEmpty()) return parsed
        }

        val streams = root.field("streams") as? JsonArray
        if (streams != null) {
            val parsed = streams.mapNotNull { item ->
                val label = item.str("server_name") ?: item.str("name") ?: "سيرفر"
                streamInfo(item, label)
            }
            if (parsed.isNotEmpty()) return parsed
        }

        val data = root.field("data") ?: return emptyList()
        val raw = data.field("url") ?: data
        return listOfNotNull(streamInfo(raw, data.str("name") ?: "سيرفر"))
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val streams = fetchStreams(episode.url)
        return streams.map { stream ->
            Hoster(
                hosterUrl = stream.url,
                hosterName = stream.label,
                memo = buildJsonObject {
                    put("headers", buildJsonObject { stream.headers.forEach { (key, value) -> put(key, value) } })
                    put("mediatype", stream.mediaType ?: "")
                },
            )
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val memo = hoster.memo
        val memoHeaders = memo["headers"] as? JsonObject
        val hasUserAgent = memoHeaders?.keys?.any { it.equals("User-Agent", true) } == true
        val headers = Headers.Builder().apply {
            memoHeaders?.forEach { (key, value) ->
                (value as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.let { add(key, it) }
            }
            if (!hasUserAgent) add("User-Agent", "okhttp/5.1.0")
        }.build()
        val url = hoster.hosterUrl
        val resolution = Regex("(2160|1440|1080|720|480|360)").find(hoster.hosterName)?.value?.toIntOrNull()
        return listOf(
            Video(
                videoUrl = url,
                videoTitle = hoster.hosterName,
                resolution = resolution,
                headers = headers,
            ),
        )
    }
}
