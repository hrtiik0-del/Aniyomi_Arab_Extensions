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
    private val streamRegex = Regex("""https?://[^\s"'<>\\]+?(?:\.(?:m3u8|mp4)\b|\bmaster\.txt\b)[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)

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

    private fun isPlaceholderImage(url: String): Boolean {
        val file = url.substringBefore('?').substringBefore('#').substringAfterLast('/').lowercase()
        return listOf(
            "logo", "favicon", "placeholder", "blank", "loading", "no-image",
            "no_image", "avatar", "default",
        ).any { it in file }
    }

    private fun Element.extractImageUrl(): String {
        val scopes = mutableListOf<Element>()
        scopes.add(this)
        parents().take(8).forEach { scopes.add(it) }

        fun resolveImage(rawValue: String): String {
            val raw = rawValue.trim()
            if (raw.isBlank()) return ""
            val cssUrl = Regex("""url\(['"]?(.*?)['"]?\)""", RegexOption.IGNORE_CASE)
                .find(raw)?.groupValues?.get(1)
            val candidates = if (raw.contains(",") && !raw.startsWith("data:")) {
                raw.split(",").map { it.trim().substringBefore(" ").trim() }
            } else {
                listOf(cssUrl ?: raw)
            }
            for (candidateValue in candidates) {
                val candidate = candidateValue.trim().trim('"', '\'')
                val lower = candidate.lowercase()
                if (candidate.isBlank() || lower.startsWith("data:") ||
                    lower.contains("placeholder") || lower.contains("blank.gif") ||
                    lower.contains("no-image") || lower.contains("loading.gif")
                ) continue
                val resolved = absolute(candidate)
                if ((resolved.startsWith("http://") || resolved.startsWith("https://")) &&
                    !isPlaceholderImage(resolved)
                ) return resolved
            }
            return ""
        }

        val imageAttributes = listOf(
            "data-poster", "data-poster-url", "data-image", "data-image-url",
            "data-bg", "data-background", "data-lazy-src", "data-src",
            "data-original", "data-original-src", "data-thumb", "data-lazy",
            "data-lazy-srcset", "data-srcset", "srcset", "src", "poster", "style",
        )

        for (scope in scopes) {
            val candidates = mutableListOf<Element>()
            if (scope.tagName() == "img" || scope.tagName() == "source") candidates.add(scope)
            candidates.addAll(
                scope.select(
                    "img, picture source, [data-poster], [data-poster-url], [data-image], " +
                        "[data-image-url], [data-bg], [data-background], [data-bgset], " +
                        "[data-src], [data-lazy-src], [data-original], [style*=background]",
                ),
            )
            for (image in candidates.distinct()) {
                for (key in imageAttributes) {
                    val resolved = resolveImage(image.attr(key))
                    if (resolved.isNotBlank()) return resolved
                }
            }
            for (key in listOf("data-bg", "data-background", "data-poster", "data-bgset", "style")) {
                val resolved = resolveImage(scope.attr(key))
                if (resolved.isNotBlank()) return resolved
            }
        }
        return ""
    }

    private fun Element.toAnime(): SAnime? {
        val href = attr("abs:href").substringBefore("#").trim()
        if (!href.startsWith(baseUrl) || !Regex("/anime/[^/]+/?(?:$|[?#])").containsMatchIn(href)) return null
        if (href.contains("/episode/")) return null

        val imageElement = firstElement("img")
        // Some catalog cards keep their poster on the surrounding card or use lazy/background attributes.
        val image = extractImageUrl()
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
            // Prefer the actual anime artwork in the page content. The site's og:image
            // and broad .anime-info container can point to the Anime4Up logo/ad instead.
            val posterSelectors = listOf(
                ".anime-poster img", ".poster img", ".anime-cover img", ".anime-thumbnail img",
                "img.wp-post-image", "img[alt*=بوستر]", "img[alt*=Tokyo]", "article img", "figure img",
                ".anime-poster", ".poster", "meta[name=twitter:image]", "meta[property=og:image]",
            )
            val poster = posterSelectors.asSequence()
                .flatMap { selector -> doc.select(selector).asSequence() }
                .distinct()
                .mapNotNull { element ->
                    val image = if (element.tagName() == "meta") absolute(element.attr("content"))
                        else element.extractImageUrl()
                    image.takeIf { it.startsWith("http") && !isPlaceholderImage(it) }
                }.firstOrNull()
            thumbnail_url = poster ?: thumbnail_url
        }
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val doc = document(anime.url) ?: return emptyList()
        return doc.select("a[href*='/episode/']").mapNotNull { a ->
            val href = a.attr("abs:href").trim()
            if (href.isBlank() || !href.startsWith("$baseUrl/episode/")) return@mapNotNull null
            val cleanUrl = href.substringBefore("?").substringBefore("#")
            val label = a.text().replace(Regex("""\s+"""), " ").trim()
            // Ignore promotional links occasionally placed among the episode cards.
            if (label.contains("مشاهدة وتحميل الآن", true) ||
                label.contains("شاهد الآن", true) ||
                label.contains("تحميل الآن", true)
            ) return@mapNotNull null

            // Prefer the visible episode label. Only fall back to an explicit episode token
            // in the URL; generic numbers can accidentally read a season/year from the anime slug.
            val number = Regex("""(?:الحلقة|حلقة|episode|ep)[^0-9]{0,8}(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
                .find(label)?.groupValues?.get(1)?.toFloatOrNull()
                ?: Regex("""(?:الحلقة|حلقة|episode|ep)[^0-9]{0,8}(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
                    .find(cleanUrl)?.groupValues?.get(1)?.toFloatOrNull()
                ?: return@mapNotNull null

            val episodeName = if (label.isBlank() || label.length > 70 ||
                !Regex("""(الحلقة|حلقة|episode|ep)""", RegexOption.IGNORE_CASE).containsMatchIn(label)
            ) "الحلقة $number" else label

            SEpisode.create().apply {
                url = cleanUrl
                name = episodeName
                episode_number = number
                preview_url = a.extractImageUrl().takeIf { it.startsWith("http") }
            }
        }.distinctBy { it.url }.sortedBy { it.episode_number }
    }

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val doc = document(episode.url) ?: return emptyList()
        val episodeId = Regex("""postid-(\d+)""").find(doc.body().className())?.groupValues?.get(1)
            ?: Regex("""postid-(\d+)""").find(doc.html())?.groupValues?.get(1)
            ?: Regex("""(?:post|episode)[-_]?(?:id)?[-_=: ]+(\d+)""", RegexOption.IGNORE_CASE)
                .find(doc.selectFirst("[id*=post-], [id*=episode-]")?.id().orEmpty())?.groupValues?.get(1)
            ?: doc.selectFirst("input[name=post_id], input[name=episode_id]")?.attr("value")
                ?.takeIf { it.matches(Regex("""\d+""")) }

        // Anime4Up has used data-ep-url on server anchors as well as data-watch IDs.
        // Prefer the concrete player URL when it is present; use the AJAX route only for IDs.
        val hosters = linkedMapOf<String, Hoster>()
        val selector = "#episode-servers li, #episode-servers li a, #episode-servers [data-ep-url], " +
            "#episode-servers [data-watch], [data-ep-url], [data-watch]"
        for (row in doc.select(selector)) {
            val anchor = row.selectFirst("a[data-ep-url], a[data-watch]") ?: row
            val directRaw = anchor.attr("data-ep-url").trim()
                .ifBlank { row.attr("data-ep-url").trim() }
            val serverId = anchor.attr("data-watch").trim()
                .ifBlank { row.attr("data-watch").trim() }
                .ifBlank { row.selectFirst("[data-watch]")?.attr("data-watch")?.trim().orEmpty() }

            val serverName = anchor.selectFirst(
                ".watch-server-name, .server-name, .server, .watch-name, [data-server-name]",
            )?.text()?.trim()?.ifBlank { null }
                ?: anchor.attr("data-server-name").trim().ifBlank { null }
                ?: row.attr("data-server-name").trim().ifBlank { null }
                ?: anchor.attr("aria-label").trim().ifBlank { null }
                ?: anchor.attr("title").trim().ifBlank { null }
                ?: anchor.text().trim().ifBlank { row.text().trim() }.ifBlank { "Server" }

            val qualityText = row.selectFirst(".quality, .server-quality, [data-quality]")
                ?.let { el -> el.text().trim().ifBlank { el.attr("data-quality").trim() } }
                .orEmpty()
            val label = if (qualityText.isBlank() || serverName.contains(qualityText, true)) {
                serverName
            } else {
                serverName + " (" + qualityText + ")"
            }

            if (directRaw.isNotBlank()) {
                val directUrl = absolute(directRaw, episode.url)
                if (directUrl.startsWith("http")) {
                    hosters.putIfAbsent(
                        directUrl,
                        Hoster(
                            hosterUrl = directUrl,
                            hosterName = label,
                            memo = buildJsonObject {
                                put("episode", episode.url)
                                put("directUrl", directUrl)
                            },
                        ),
                    )
                    continue
                }
            }

            if (serverId.isBlank() || episodeId.isNullOrBlank()) continue
            hosters.putIfAbsent(
                "watch:$serverId",
                Hoster(
                    hosterUrl = episode.url + "#anime4up-server-" + serverId,
                    hosterName = label,
                    // Keep the server list visible immediately; resolve only the selected server after a tap.
                    memo = buildJsonObject {
                        put("episode", episode.url)
                        put("episodeId", episodeId)
                        put("serverId", serverId)
                        put("serverName", serverName)
                        put("quality", qualityText)
                    },
                ),
            )
        }
        return hosters.values.toList()
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val episodeUrl = hoster.memo["episode"]?.jsonPrimitive?.contentOrNull ?: baseUrl
        val directUrl = hoster.memo["directUrl"]?.jsonPrimitive?.contentOrNull
        val episodeId = hoster.memo["episodeId"]?.jsonPrimitive?.contentOrNull
        val serverId = hoster.memo["serverId"]?.jsonPrimitive?.contentOrNull
        val serverName = hoster.memo["serverName"]?.jsonPrimitive?.contentOrNull ?: hoster.hosterName
        val qualityText = hoster.memo["quality"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val quality = Regex("""(2160|1440|1080|720|480|360)""")
            .find(qualityText)?.value?.toIntOrNull()
        val title = if (qualityText.isBlank()) serverName else serverName + " (" + qualityText + ")"

        val playUrl = if (!directUrl.isNullOrBlank()) {
            directUrl
        } else {
            val id = episodeId ?: document(episodeUrl)?.let { doc ->
                Regex("""postid-(\d+)""").find(doc.body().className())?.groupValues?.get(1)
                    ?: Regex("""postid-(\d+)""").find(doc.html())?.groupValues?.get(1)
            } ?: return emptyList()
            val selectedServer = serverId ?: return emptyList()
            val endpoint = episodeUrl.toHttpUrl().newBuilder()
                .addQueryParameter("a4sl_media", "1")
                .build()
            val form = FormBody.Builder()
                .add("ep", id)
                .add("kind", "watch")
                .add("id", selectedServer)
                .build()
            val headers = requestHeaders.newBuilder()
                .set("Referer", episodeUrl)
                .set("Origin", baseUrl)
                .set("X-Requested-With", "XMLHttpRequest")
                .set("Accept", "application/json, text/plain, */*")
                .build()

            val playPayload = try {
                client.post(endpoint, headers, form, ensureSuccess = false).use { response ->
                    if (response.isSuccessful) response.body.string() else return emptyList()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return emptyList()
            }
            extractPlayUrl(playPayload, episodeUrl)
        }
        if (playUrl.isBlank()) return emptyList()

        val found = linkedMapOf<String, Video>()
        val visited = mutableSetOf<String>()

        suspend fun scan(url: String, referer: String, depth: Int) {
            val link = absolute(url, referer)
            if (!link.startsWith("http") || depth > 4 || !visited.add(link)) return

            if (streamRegex.containsMatchIn(link)) {
                found.putIfAbsent(
                    link,
                    Video(
                        videoUrl = link,
                        videoTitle = title,
                        resolution = quality ?: Regex("""(2160|1440|1080|720|480|360)""")
                            .find(link)?.value?.toIntOrNull(),
                        headers = requestHeaders.newBuilder().set("Referer", referer).build(),
                    ),
                )
                return
            }

            val host = runCatching { link.toHttpUrl().host.lowercase() }.getOrDefault("")
            if (host.contains("megamax") || host.contains("share4max")) {
                val mirrors = inertiaMirrorLinks(link, referer)
                for (mirror in mirrors) scan(mirror, link, depth + 1)
                // Keep scanning the original player page as a fallback: mirrors can be
                // advertised but unavailable, while the iframe itself may still contain media.
            }

            val result = playerBody(link, referer) ?: return
            val html = result.first
            val finalUrl = result.second
            val unpacked = unpackPackedJs(html).orEmpty()
            val content = (html + "\n" + unpacked)
                .replace("\\/", "/")
                .replace("\\u0026", "&")
                .replace("&amp;", "&")

            streamRegex.findAll(content).forEach { match ->
                val media = match.value.trimEnd(')', ';', ',')
                if (media.startsWith("http")) {
                    found.putIfAbsent(
                        media,
                        Video(
                            videoUrl = media,
                            videoTitle = title,
                            resolution = quality ?: Regex("""(2160|1440|1080|720|480|360)""")
                                .find(media)?.value?.toIntOrNull(),
                            headers = requestHeaders.newBuilder().set("Referer", finalUrl).build(),
                        ),
                    )
                }
            }

            val player = Jsoup.parse(html, finalUrl)
            player.select("video[src], video source[src], source[src], video[data-src], source[data-src]").forEach { source ->
                val media = source.attr("abs:src").ifBlank {
                    absolute(source.attr("data-src").ifBlank { source.attr("src") }, finalUrl)
                }
                if (streamRegex.containsMatchIn(media)) {
                    found.putIfAbsent(
                        media,
                        Video(
                            videoUrl = media,
                            videoTitle = title,
                            resolution = quality,
                            headers = requestHeaders.newBuilder().set("Referer", finalUrl).build(),
                        ),
                    )
                }
            }

            player.select("iframe[src], iframe[data-src], iframe[data-lazy-src]").forEach { frame ->
                val child = frame.attr("abs:src").ifBlank {
                    absolute(
                        frame.attr("data-src").ifBlank { frame.attr("data-lazy-src") },
                        finalUrl,
                    )
                }
                if (child.startsWith("http") &&
                    !child.contains("google", true) &&
                    !child.contains("doubleclick", true) &&
                    !child.contains("googlesyndication", true)
                ) {
                    scan(child, finalUrl, depth + 1)
                }
            }
        }

        scan(playUrl, episodeUrl, 0)
        return found.values.toList()
    }

    private fun extractPlayUrl(payload: String, referer: String): String {
        fun normalize(value: String): String = value
            .replace("\\\\/", "/")
            .replace("\\\\u0026", "&")
            .replace("\\u0026", "&")
            .replace("\\\\u003d", "=")
            .replace("&amp;", "&")
            .replace("\\/", "/")
            .trim()
            .trim('"', '\'')

        fun fromHtml(value: String): String {
            val fragment = Jsoup.parse(value, referer)
            val selectors = listOf(
                "iframe[src]", "iframe[data-src]", "iframe[data-lazy-src]", "iframe[data-url]",
                "video[src]", "video[data-src]", "video source[src]", "source[src]",
                "source[data-src]", "embed[src]", "[data-embed]", "[data-url]",
            )
            for (selector in selectors) {
                for (element in fragment.select(selector)) {
                    val raw = listOf(
                        element.attr("src"), element.attr("data-src"),
                        element.attr("data-lazy-src"), element.attr("data-url"),
                        element.attr("data-embed"),
                    ).firstOrNull { it.isNotBlank() } ?: continue
                    val resolved = absolute(normalize(raw), referer)
                    if (resolved.startsWith("http://") || resolved.startsWith("https://")) return resolved
                }
            }
            return ""
        }

        fun walkJson(element: kotlinx.serialization.json.JsonElement, depth: Int = 0): String {
            if (depth > 8) return ""
            return when (element) {
                is kotlinx.serialization.json.JsonObject -> {
                    val preferred = listOf("play", "url", "src", "link", "embed", "iframe", "player", "data")
                    for (key in preferred) {
                        val child = element[key] ?: continue
                        val found = walkJson(child, depth + 1)
                        if (found.isNotBlank()) return found
                    }
                    element.values.firstNotNullOfOrNull { child ->
                        walkJson(child, depth + 1).takeIf { it.isNotBlank() }
                    }.orEmpty()
                }
                is kotlinx.serialization.json.JsonArray -> element.firstNotNullOfOrNull { child ->
                    walkJson(child, depth + 1).takeIf { it.isNotBlank() }
                }.orEmpty()
                is kotlinx.serialization.json.JsonPrimitive -> {
                    if (!element.isString) return ""
                    val value = normalize(element.content)
                    when {
                        value.startsWith("http://") || value.startsWith("https://") ->
                            value
                        value.startsWith("//") -> "https:$value"
                        value.startsWith("{") || value.startsWith("[") ->
                            runCatching {
                                walkJson(kotlinx.serialization.json.Json.parseToJsonElement(value), depth + 1)
                            }.getOrDefault("")
                        value.contains("<iframe", true) || value.contains("<video", true) ->
                            fromHtml(value)
                        else -> ""
                    }
                }
                else -> ""
            }
        }

        val normalized = normalize(payload)
        val jsonResult = runCatching {
            walkJson(kotlinx.serialization.json.Json.parseToJsonElement(normalized))
        }.getOrDefault("")
        if (jsonResult.isNotBlank()) return jsonResult

        val htmlResult = fromHtml(normalized)
        if (htmlResult.isNotBlank()) return htmlResult

        // Some server responses wrap the player URL in escaped JavaScript/JSON text.
        val candidates = Regex("""(?:(?:https?:)?//)[^\s"'<>\\]+""")
            .findAll(normalized)
            .map { normalize(it.value) }
        return candidates.firstOrNull { candidate ->
            val resolved = absolute(candidate, referer)
            resolved.startsWith("http") &&
                (resolved.contains("embed", true) || resolved.contains("player", true) ||
                    resolved.contains("watch", true) || resolved.contains("iframe", true))
        }?.let { absolute(it, referer) }.orEmpty()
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
