package eu.kanade.tachiyomi.animeextension.ar.anime4up

import android.util.Base64

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.model.Track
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
import java.net.URLDecoder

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
        val cleanUrl = url.substringBefore('?').substringBefore('#').lowercase()
        val file = cleanUrl.substringAfterLast('/')
        return listOf(
            "logo", "favicon", "placeholder", "blank", "loading", "no-image",
            "no_image", "noimage", "avatar", "default", "site-icon", "app-icon",
            "no-photo", "no-poster", "noposter",
        ).any { it in file } ||
            cleanUrl.endsWith("/favicon.ico") ||
            cleanUrl.contains("/assets/placeholders/")
    }

    private fun Element.extractImageUrl(): String {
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
                    lower.startsWith("javascript:") || lower.contains("placeholder") ||
                    lower.contains("blank.gif") || lower.contains("no-image") ||
                    lower.contains("loading.gif")
                ) continue
                val resolved = absolute(candidate)
                if ((resolved.startsWith("http://") || resolved.startsWith("https://")) &&
                    !isPlaceholderImage(resolved)
                ) return resolved
            }
            return ""
        }

        val imageAttributes = listOf(
            "data-poster", "data-poster-url", "data-poster-src", "data-cover",
            "data-thumbnail", "data-thumb", "data-image", "data-image-url", "data-img",
            "data-background-image", "data-bg-url", "data-bgset", "data-bg",
            "data-background", "data-lazy-src", "data-src", "data-original",
            "data-original-src", "data-lazy", "data-lazy-srcset", "data-srcset",
            "srcset", "src", "poster", "style",
        )
        val scopes = mutableListOf<Element>()
        scopes.add(this)
        // Search deeper only through card-like ancestors; never scan the whole page,
        // which can accidentally select the site logo or another anime's poster.
        parents().take(8).forEach { parent ->
            val marker = (parent.className() + " " + parent.id()).lowercase()
            val cardLike = listOf(
                "anime", "poster", "cover", "thumbnail", "thumb", "card", "entry",
                "post", "item", "film", "movie",
            ).any { it in marker }
            val pageContainer = listOf(
                "header", "footer", "nav", "menu", "sidebar", "wrapper", "swiper-wrapper",
                "grid", "container", "content",
            ).any { it in marker }
            if (cardLike && !pageContainer) scopes.add(parent)
        }

        val selector = "img, picture source, [data-poster], [data-poster-url], [data-poster-src], " +
            "[data-cover], [data-thumbnail], [data-thumb], [data-image], [data-image-url], " +
            "[data-img], [data-bg], [data-bgset], [data-bg-url], [data-background], " +
            "[data-background-image], [data-src], [data-srcset], [data-lazy-src], " +
            "[data-lazy-srcset], [data-original], [style*=background]"
        for (scope in scopes) {
            val candidates = mutableListOf<Element>()
            if (scope.tagName() == "img" || scope.tagName() == "source" ||
                scope.hasAttr("data-poster") || scope.hasAttr("data-src")
            ) candidates.add(scope)
            candidates.addAll(scope.select(selector))

            for (image in candidates.distinct()) {
                val descriptor = (
                    image.className() + " " + image.attr("alt") + " " +
                        image.attr("title") + " " + image.attr("aria-label")
                    ).lowercase()
                if (listOf("site-logo", "logo", "avatar", "favicon").any { it in descriptor }) continue

                for (key in imageAttributes) {
                    val resolved = resolveImage(image.attr(key))
                    if (resolved.isNotBlank()) return resolved
                }
            }

            for (key in listOf("data-bg", "data-bgset", "data-background", "data-poster", "style")) {
                val resolved = resolveImage(scope.attr(key))
                if (resolved.isNotBlank()) return resolved
            }
        }
        return ""
    }

    private fun Document.extractEpisodeId(): String? {
        val attributeSelectors = listOf(
            "[data-episode-id]", "[data-episode_id]", "[data-post-id]", "[data-post_id]",
            "[data-postid]", "[data-ep-id]", "input[name=post_id]", "input[name=episode_id]",
            "input[name=post]", "input[name=ep_id]", "meta[name=post_id]",
        )
        for (selector in attributeSelectors) {
            val element = selectFirst(selector) ?: continue
            val value = listOf(
                "data-episode-id", "data-episode_id", "data-post-id", "data-post_id",
                "data-postid", "data-ep-id", "value", "content",
            ).firstNotNullOfOrNull { key ->
                element.attr(key).trim().takeIf { it.matches(Regex("""\d+""")) }
            }
            if (!value.isNullOrBlank()) return value
        }

        val html = html()
        val patterns = listOf(
            Regex("""postid-(\d+)""", RegexOption.IGNORE_CASE),
            Regex("""post-(\d+)""", RegexOption.IGNORE_CASE),
            Regex("""episode-(\d+)""", RegexOption.IGNORE_CASE),
            Regex("""(?:const|let|var)\s+(?:episodeId|episode_id|postId|post_id|epId|ep_id)\s*=\s*["']?(\d+)""", RegexOption.IGNORE_CASE),
            Regex("""["'](?:episode_id|episodeId|ep_id|epId|post_id|postId|postid|wp_post_id)["']\s*:\s*["']?(\d+)""", RegexOption.IGNORE_CASE),
            Regex("""\b(?:episodeId|episode_id|ep_id|epId|post_id|postId|postid|wp_post_id)\s*[:=]\s*["']?(\d+)""", RegexOption.IGNORE_CASE),
        )
        return patterns.firstNotNullOfOrNull { pattern ->
            pattern.find(html)?.groupValues?.get(1)
        }
    }

    private fun Element.toAnime(): SAnime? {
        val href = attr("abs:href").substringBefore("#").trim()
        if (!href.startsWith(baseUrl) || !Regex("/anime/[^/]+/?(?:$|[?#])").containsMatchIn(href)) return null
        if (href.contains("/episode/")) return null

        val imageElement = firstElement("img, picture source")
        // Try every card image before falling back to a background-style poster.
        val image = select(
            "img, picture source, [data-poster], [data-poster-url], [data-cover], " +
                "[data-thumbnail], [data-bg], [data-bgset], [data-background], [data-img], " +
                "[style*=background]",
        ).asSequence()
            .mapNotNull { it.extractImageUrl().takeIf { url -> url.startsWith("http") } }
            .firstOrNull()
            ?: extractImageUrl().takeIf { it.startsWith("http") }.orEmpty()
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

    // Homepage carousels are separate sections. Parsing the whole homepage for both
    // lists mixes pinned, seasonal, and recently-added titles into the same result.
    private fun Document.sectionAnimeCards(headingPattern: Regex): List<SAnime> {
        val heading = select("h1,h2,h3,h4,h5,h6")
            .firstOrNull { element ->
                val text = element.text().replace(Regex("""\s+"""), " ").trim()
                headingPattern.matches(text)
            } ?: return emptyList()

        return heading.parents().take(6).firstNotNullOfOrNull { container ->
            container.select("a[href*='/anime/']")
                .mapNotNull { it.toAnime() }
                .distinctBy { it.url }
                .takeIf { it.isNotEmpty() }
        }.orEmpty()
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val doc = document(baseUrl) ?: return AnimesPage(emptyList(), false)

        // The pinned carousel contains only a handful of titles. Build the popular
        // tab from every anime card exposed on the homepage, keeping pinned titles first.
        val pinned = doc.sectionAnimeCards(Regex("""الأنميات\s+المثبتة"""))
        val homepageAnime = doc.animeCards()
        val items = (pinned + homepageAnime).distinctBy { it.url }
        return AnimesPage(items, false)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val doc = document(baseUrl) ?: return AnimesPage(emptyList(), false)
        val items = doc.sectionAnimeCards(Regex("""أحدث\s+الأنميات"""))
        return AnimesPage(items, false)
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
        val actionText = Regex("""مشاهدة\\s*(?:و|&amp;)?\\s*تحميل(?:\\s+الآن)?|شاهد\\s+الآن|تحميل\\s+الآن""", RegexOption.IGNORE_CASE)
        val episodeToken = Regex("""(?:الحلقة|حلقة|episode|ep)[^0-9٠-٩۰-۹]{0,12}([0-9٠-٩۰-۹]+(?:[.,٫][0-9٠-٩۰-۹]+)?)""", RegexOption.IGNORE_CASE)

        fun normalizeDigits(value: String): String = value
            .replace(Regex("[٠-٩]")) { (it.value[0].code - '٠'.code).toString() }
            .replace(Regex("[۰-۹]")) { (it.value[0].code - '۰'.code).toString() }

        fun decoded(value: String): String = runCatching {
            URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
        }.getOrDefault(value)

        return doc.select(
            "a[href*='/episode/'], a[data-href*='/episode/'], a[data-url*='/episode/'], " +
                "[data-episode-url], [data-episode-link]"
        ).mapNotNull { a ->
            val rawHref = listOf(
                a.attr("abs:href"), a.attr("data-href"), a.attr("data-url"),
                a.attr("data-episode-url"), a.attr("data-episode-link"),
            ).firstOrNull { it.isNotBlank() }.orEmpty()
            val href = absolute(rawHref, anime.url).trim()
            if (href.isBlank()) return@mapNotNull null

            val parsed = runCatching { href.toHttpUrl() }.getOrNull() ?: return@mapNotNull null
            val siteHost = runCatching { baseUrl.toHttpUrl().host }.getOrNull()
            if (parsed.host != siteHost || !parsed.encodedPath.contains("/episode/")) return@mapNotNull null

            val cleanUrl = parsed.newBuilder().query(null).fragment(null).build().toString()
            val label = (a.text() + " " + a.attr("title") + " " + a.attr("aria-label"))
                .replace(Regex("""\\s+"""), " ").trim()
            val searchable = normalizeDigits(decoded(label + " " + cleanUrl))
            if (actionText.containsMatchIn(searchable) && !episodeToken.containsMatchIn(searchable)) {
                return@mapNotNull null
            }

            val numberText = episodeToken.find(searchable)?.groupValues?.get(1)
                ?: return@mapNotNull null
            val number = numberText.replace(',', '.').replace('٫', '.').toFloatOrNull()
                ?: return@mapNotNull null

            val cleanLabel = label.replace(actionText, " ").trim()
            val episodeName = if (cleanLabel.isBlank() || cleanLabel.length > 70 ||
                !episodeToken.containsMatchIn(normalizeDigits(decoded(cleanLabel)))
            ) "الحلقة $number" else cleanLabel

            SEpisode.create().apply {
                url = cleanUrl
                name = episodeName
                episode_number = number
                preview_url = a.extractImageUrl().takeIf { it.startsWith("http") }
            }
        }
            .distinctBy { it.url }
            .sortedWith(compareBy<SEpisode> { it.episode_number }.thenBy { it.url })
    }
    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val doc = document(episode.url) ?: return emptyList()
        val episodeId = doc.extractEpisodeId()

        val hosters = linkedMapOf<String, Hoster>()
        val serverAttributeSelector = "[data-watch], [data-ep-url], [data-server-id], " +
            "[data-server], [data-server-url], [data-embed], [data-embed-url], [data-player-url]"
        val selector = "#episode-servers li, #episode-servers a, #episode-servers button, " +
            "ul[id*=episode-servers] li, [id*=episode-servers] [role=tab], " +
            ".watch-servers li, .watch-servers a, .servers-list li, " +
            "[class*=server-item], [class*=server-button], [class*=watch-server], " +
            "$serverAttributeSelector, #episode-servers [onclick], .watch-servers [onclick], " +
            "[class*=server] [onclick]"

        val serverAttributes = listOf(
            "data-watch", "data-ep-url", "data-server-id", "data-server",
            "data-server-url", "data-embed", "data-embed-url", "data-player-url",
        )
        val directAttributes = listOf(
            "data-ep-url", "data-embed", "data-embed-url", "data-server-url",
            "data-player-url", "data-url", "data-link", "data-src", "src", "href",
        )
        val urlPattern = Regex("""(?:(?:https?:)?//)[^\s"'<>\\]+|(?:/|\./|\.\./)[^\s"'<>\\]+""")
        val idPatterns = listOf(
            Regex("""(?i)(?:watch|server|player|embed)[\w$]*\s*[:=(]\s*['"]?([A-Za-z0-9_-]{2,})"""),
            Regex("""(?i)(?:open|load|play|select|change)[\w$]*(?:Server|Player|Hoster)\s*\(\s*['"]?([A-Za-z0-9_-]{2,})"""),
        )

        for (candidate in doc.select(selector)) {
            val serverNode = if (serverAttributes.any { candidate.hasAttr(it) }) {
                candidate
            } else {
                candidate.selectFirst(serverAttributeSelector) ?: candidate
            }
            val row = (listOf(candidate) + candidate.parents().take(6)).firstOrNull { element ->
                val marker = (element.className() + " " + element.id()).lowercase()
                val isContainer = listOf(
                    "server-list", "servers-list", "servers-container", "hosters-list",
                    "players-list", "episode-servers",
                ).any { it in marker } && element.tagName() != "li"
                val isServerItem = listOf(
                    "server-item", "server-button", "watch-server", "server-option",
                    "hoster-item", "player-item", "server-tab",
                ).any { it in marker }
                !isContainer && (element.tagName() == "li" || isServerItem)
            } ?: candidate
            val elements = (
                listOf(serverNode, candidate, row) +
                    row.select("$serverAttributeSelector, a[href], iframe[src], button, [onclick]")
                ).distinct()
            val contextElements = elements + candidate.parents().take(6)
            val contextMarker = contextElements
                .joinToString(" ") { it.className() + " " + it.id() }.lowercase()
            val inServerContext =
                listOf(
                    "episode-servers", "watch-servers", "server-item", "server-button",
                    "watch-server", "server-option", "hoster-item", "player-item", "server-tab",
                ).any { it in contextMarker } ||
                    (candidate.tagName() == "li" && candidate.parents().any { parent ->
                        val marker = (parent.className() + " " + parent.id()).lowercase()
                        listOf("server-list", "servers-list", "servers-container", "hosters-list")
                            .any { it in marker }
                    })
            val hasServerSignal = elements.any { element ->
                serverAttributes.any { element.hasAttr(it) }
            }
            if (!hasServerSignal && !inServerContext) continue

            val rawValues = elements.flatMap { element ->
                directAttributes.mapNotNull { key ->
                    element.attr(key).trim().takeIf { it.isNotBlank() }
                } + listOf("onclick").mapNotNull { key ->
                    element.attr(key).trim().takeIf { it.isNotBlank() }
                }
            }
            val directUrl = rawValues.firstNotNullOfOrNull { raw ->
                val normalized = raw
                    .replace("\\/", "/")
                    .replace("&amp;", "&")
                    .trim()
                val possibleUrls = (listOf(normalized) + urlPattern.findAll(normalized).map { it.value })
                    .distinct()
                possibleUrls.firstNotNullOfOrNull { value ->
                    if (!(value.startsWith("http", true) || value.startsWith("//") ||
                            value.startsWith("/") || value.startsWith("./") || value.startsWith("../"))
                    ) {
                        null
                    } else {
                        val resolved = absolute(value, episode.url)
                        val parsed = runCatching { resolved.toHttpUrl() }.getOrNull()
                        val host = parsed?.host?.lowercase().orEmpty()
                        val path = parsed?.encodedPath?.lowercase().orEmpty()
                        val blockedHost = listOf(
                            "facebook.com", "twitter.com", "x.com", "instagram.com",
                            "t.me", "doubleclick.net", "googlesyndication.com",
                            "googleadservices.com",
                        ).any { host == it || host.endsWith(".$it") }
                        if (parsed != null && !blockedHost &&
                            !(host.endsWith("animee4up.com") &&
                                (path.contains("/episode/") || path.contains("/anime/")))
                        ) resolved else null
                    }
                }
            }.orEmpty()

            fun isIdValue(raw: String): Boolean =
                raw.isNotBlank() && !raw.startsWith("http", true) &&
                    !raw.startsWith("//") && !raw.startsWith("/") &&
                    raw.matches(Regex("""[A-Za-z0-9_-]{2,80}"""))

            // Prefer explicit identifier attributes. data-server is a fallback because
            // some templates use it as a display name rather than an AJAX key.
            val explicitId = elements.firstNotNullOfOrNull { element ->
                listOf("data-watch", "data-server-id", "data-id", "data-value", "value")
                    .firstNotNullOfOrNull { key ->
                        element.attr(key).trim().takeIf(::isIdValue)
                    }
            }
            val genericServerId = elements.firstNotNullOfOrNull { element ->
                element.attr("data-server").trim().takeIf(::isIdValue)
            }
            val onclickId = elements.asSequence()
                .map { it.attr("onclick") }
                .filter { it.isNotBlank() }
                .flatMap { raw -> idPatterns.asSequence().mapNotNull { it.find(raw)?.groupValues?.get(1) } }
                .firstOrNull(::isIdValue)
            val elementId = elements.asSequence()
                .map { it.id() }
                .mapNotNull { Regex("""(?:server|hoster|watch)[_-]([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) }
                .firstOrNull()
            val serverId = (explicitId ?: genericServerId ?: onclickId ?: elementId).orEmpty()

            val rawName = row.selectFirst(
                ".watch-server-name, .server-name, .server, .watch-name, [data-server-name], [data-server]",
            )?.text()?.trim()?.ifBlank { null }
                ?: serverNode.attr("data-server-name").trim().ifBlank { null }
                ?: row.attr("data-server-name").trim().ifBlank { null }
                ?: serverNode.attr("aria-label").trim().ifBlank { null }
                ?: serverNode.attr("title").trim().ifBlank { null }
                ?: row.text().trim().ifBlank { "Server" }

            val serverName = rawName
                .replace(Regex("""(?i)^(?:تشغيل|مشاهدة)\s+(?:سيرفر|الخادم)\s*"""), "")
                .replace(Regex("""\s+"""), " ")
                .trim()
                .ifBlank { "Server" }

            val qualityText = row.selectFirst(
                ".quality, .server-quality, [data-quality], [data-resolution], [data-res]",
            )?.let { element ->
                element.text().trim().ifBlank {
                    element.attr("data-quality").ifBlank {
                        element.attr("data-resolution").ifBlank { element.attr("data-res") }
                    }
                }
            }.orEmpty().ifBlank {
                listOf(
                    serverNode.attr("data-quality"), row.attr("data-quality"),
                    serverNode.attr("data-resolution"), row.attr("data-resolution"),
                    serverNode.attr("data-res"), row.attr("data-res"),
                ).firstOrNull { it.isNotBlank() }.orEmpty()
            }

            val normalizedQuality = when (qualityText.trim().uppercase()) {
                "FHD" -> "FHD 1080p"
                "UHD" -> "UHD 2160p"
                "HD" -> "HD 720p"
                "SD" -> "SD 480p"
                else -> qualityText.trim()
            }
            val label = if (normalizedQuality.isBlank() ||
                serverName.contains(normalizedQuality, true)
            ) serverName else "$serverName • $normalizedQuality"

            if (directUrl.isNotBlank()) {
                hosters.putIfAbsent(
                    "direct:$directUrl",
                    Hoster(
                        hosterUrl = directUrl,
                        hosterName = label,
                        memo = buildJsonObject {
                            put("episode", episode.url)
                            put("directUrl", directUrl)
                            put("serverName", serverName)
                            put("quality", normalizedQuality)
                        },
                    ),
                )
            } else if (serverId.isNotBlank()) {
                hosters.putIfAbsent(
                    "watch:$serverId",
                    Hoster(
                        hosterUrl = episode.url + "#anime4up-server-" + serverId,
                        hosterName = label,
                        memo = buildJsonObject {
                            put("episode", episode.url)
                            put("episodeId", episodeId.orEmpty())
                            put("serverId", serverId)
                            put("serverName", serverName)
                            put("quality", normalizedQuality)
                        },
                    ),
                )
            }
        }
        return hosters.values.toList()
    }

    // VnxPlayer (Anime4Up2) keeps its signed HLS URL in JavaScript rather
    // than exposing a conventional .m3u8 URL. Extract it from each fresh page.
    private fun extractVnxStreamUrl(html: String, pageUrl: String): String {
        if (!html.contains("VnxPlayer", ignoreCase = true)) return ""
        val patterns = listOf(
            Regex("""(?:let|var|const)\s+streamUrl\s*=\s*["']([^"'\r\n]+)["']""", RegexOption.IGNORE_CASE),
            Regex("""["']streamUrl["']\s*:\s*["']([^"'\r\n]+)["']""", RegexOption.IGNORE_CASE),
        )
        val raw = patterns.firstNotNullOfOrNull { it.find(html)?.groupValues?.get(1) }.orEmpty()
        if (raw.isBlank()) return ""
        val normalized = raw.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&").trim()
        val resolved = absolute(normalized, pageUrl)
        val parsed = runCatching { resolved.toHttpUrl() }.getOrNull() ?: return ""
        // Signed CDN tokens are short-lived; never hardcode or cache them.
        return resolved.takeIf {
            (parsed.scheme == "https" || parsed.scheme == "http") &&
                parsed.queryParameter("token").orEmpty().isNotBlank()
        }.orEmpty()
    }

    // Anime4Up2 exposes external Arabic captions in the VnxPlayer page's tracks array.
    // Keep the subtitle URL separate from the signed video URL so AniYomi can load it as a track.
    private fun extractVnxSubtitleTracks(html: String, pageUrl: String): List<Track> {
        if (!html.contains("VnxPlayer", ignoreCase = true)) return emptyList()
        val raw = Regex("""(?:const|let|var)\s+tracks\s*=\s*(\[[\s\S]*?])\s*;""")
            .find(html)?.groupValues?.get(1) ?: return emptyList()
        val entries = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(raw).jsonArray
        }.getOrNull() ?: return emptyList()

        return entries.mapNotNull { entry ->
            val data = runCatching { entry.jsonObject }.getOrNull() ?: return@mapNotNull null
            val rawUrl = data["file"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val url = absolute(rawUrl, pageUrl)
            if (!url.startsWith("https://") && !url.startsWith("http://")) return@mapNotNull null
            val language = data["label"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: data["srclang"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: "Arabic"
            Track(url, language)
        }.distinctBy { it.url }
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
            val id = episodeId?.takeIf { it.isNotBlank() }
                ?: document(episodeUrl)?.extractEpisodeId()
                ?: return emptyList()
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
                        preferred = true,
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
            val vnxStream = extractVnxStreamUrl(html, finalUrl)
            if (vnxStream.isNotBlank()) {
                found.putIfAbsent(
                    vnxStream,
                    Video(
                        videoUrl = vnxStream,
                        videoTitle = title,
                        preferred = true,
                        resolution = quality,
                        headers = requestHeaders.newBuilder()
                            .set("Referer", finalUrl)
                            .set("Origin", baseUrl)
                            .build(),
                        subtitleTracks = extractVnxSubtitleTracks(html, finalUrl),
                    ),
                )
                return
            }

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
                            preferred = true,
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
                            preferred = true,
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
