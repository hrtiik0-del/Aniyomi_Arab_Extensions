package eu.kanade.tachiyomi.animeextension.ar.animeslayer

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import extensions.utils.Source
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class AnimeSlayer : Source() {
    override fun setupPreferenceScreen(screen: PreferenceScreen) = Unit

    override val name = "AnimeSlayer"
    override val lang = "ar"
    override val baseUrl = "https://anslayer.com"
    override val supportsLatest = true

    private val apiBase = "$baseUrl/anime/public"
    private val resolverBase = "$baseUrl/la/public/api/f"
    private val headers = Headers.headersOf(
        "client-id", "android-app2",
        "Accept", "application/json, text/plain, */*",
        "User-Agent", "okhttp/5.3.2",
    )

    private fun requestJson(url: String): String? = try {
        client.get(url, headers).body.string()
    } catch (_: Exception) {
        null
    }

    private fun published(type: String, query: String? = null): List<SAnime> {
        val data = JSONObject().apply {
            put("list_type", type)
            put("just_info", "Yes")
            put("order", "desc")
            if (!query.isNullOrBlank()) put("anime_name", query)
        }
        val url = "$apiBase/animes/get-published-animes?json=" +
            URLEncoder.encode(data.toString(), "UTF-8")
        val root = requestJson(url)?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: return emptyList()
        val array = root.optJSONObject("response")?.optJSONArray("data") ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.toAnime()
        }
    }

    private fun JSONObject.toAnime(): SAnime? {
        val id = optString("anime_id").takeIf { it.isNotBlank() } ?: return null
        val title = optString("anime_name").takeIf { it.isNotBlank() } ?: return null
        return SAnime.create().apply {
            url = "$baseUrl/anime/$id"
            this.title = title
            thumbnail_url = optString("anime_cover_image_url").takeIf { it.startsWith("http") }
        }
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        return AnimesPage(published("top_anime"), false)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        return AnimesPage(published("latest_episodes"), false)
    }

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        if (page > 1 || query.isBlank()) return AnimesPage(emptyList(), false)
        return AnimesPage(published("filter", query), false)
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val id = Regex("/anime/(\\d+)").find(anime.url)?.groupValues?.get(1)
            ?: anime.url.substringAfterLast('/').toIntOrNull()?.toString()
            ?: throw Exception("Anime ID not found")
        val json = requestJson("$apiBase/anime/get-anime-details?anime_id=$id")
            ?.let { runCatching { JSONObject(it).optJSONObject("response") }.getOrNull() }
            ?: throw Exception("Anime details unavailable")

        return anime.apply {
            title = json.optString("anime_name").ifBlank { title }
            description = json.optString("anime_description").takeIf { it.isNotBlank() }
            thumbnail_url = json.optString("anime_cover_image_url")
                .takeIf { it.startsWith("http") } ?: thumbnail_url
            genre = json.optString("anime_genres").takeIf { it.isNotBlank() }
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val id = Regex("/anime/(\\d+)").find(anime.url)?.groupValues?.get(1)
            ?: anime.url.substringAfterLast('/').toIntOrNull()?.toString()
            ?: return emptyList()
        val json = requestJson("$apiBase/anime/get-anime-details?anime_id=$id")
            ?.let { runCatching { JSONObject(it).optJSONObject("response") }.getOrNull() }
            ?: return emptyList()
        val episodes = json.optJSONObject("episodes")?.optJSONArray("data") ?: return emptyList()

        return (0 until episodes.length()).mapNotNull { i ->
            val ep = episodes.optJSONObject(i) ?: return@mapNotNull null
            val epId = ep.optString("episode_id").takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val number = Regex("\\d+").find(ep.optString("episode_number"))
                ?.value?.toFloatOrNull() ?: (i + 1).toFloat()
            val token = resolveToken(ep) ?: return@mapNotNull null
            SEpisode.create().apply {
                url = token
                name = ep.optString("episode_name").ifBlank { "الحلقة ${number.toInt()}" }
                episode_number = number
            }
        }.sortedBy { it.episode_number }
    }

    private fun resolveToken(ep: JSONObject): String? {
        val urls = ep.optJSONArray("episode_urls") ?: return null
        var fallback: String? = null
        for (i in 0 until urls.length()) {
            val link = urls.optJSONObject(i)?.optString("episode_url").orEmpty()
                .replace("\\\\/", "/")
            Regex("[?&]n=([^&]+)").find(link)?.groupValues?.get(1)?.let {
                return java.net.URLDecoder.decode(it, "UTF-8")
            }
            if (fallback == null) {
                val slug = Regex("[?&]f=([^&]+)").find(link)?.groupValues?.get(1)
                val number = Regex("[?&]e=([^&]+)").find(link)?.groupValues?.get(1)
                if (slug != null && number != null) fallback = "$slug\\$number"
            }
        }
        return fallback
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> =
        listOf(Hoster(hosterUrl = episode.url, hosterName = "AnimeSlayer"))

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val token = hoster.hosterUrl
        val url = resolverBase.toHttpUrl().newBuilder()
            .addQueryParameter("n", token)
            .build()
        val body = requestJson(url.toString()) ?: return emptyList()
        val links = runCatching { JSONArray(body) }.getOrNull() ?: return emptyList()

        return (0 until links.length()).mapNotNull { i ->
            val link = links.optString(i).replace("\\\\/", "/").takeIf { it.startsWith("http") }
                ?: return@mapNotNull null
            val clean = link.substringBefore('?').lowercase()
            val direct = clean.endsWith(".m3u8") || clean.endsWith(".mp4") ||
                clean.endsWith(".mkv") || clean.endsWith(".webm")
            if (!direct) return@mapNotNull null
            val quality = Regex("(1080|720|480|360)").find(link)?.groupValues?.get(1)?.toIntOrNull()
            Video(
                videoUrl = link,
                videoTitle = "AnimeSlayer ${quality?.let { "${it}p" } ?: "Auto"}",
                resolution = quality,
                headers = Headers.headersOf("User-Agent", "Mozilla/5.0"),
            )
        }
    }
}
