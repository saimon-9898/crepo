// ! Bu araç @Kraptor123 tarafından | @Cs-GizliKeyif için yazılmıştır.

package com.kraptor

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import kotlinx.coroutines.delay
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import kotlin.random.Random

class JavGuru : MainAPI() {
    override var mainUrl = "https://jav.guru"
    override var name = "JavGuru"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val mainHeaders = mapOf(
        "User-Agent" to userAgent,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to "$mainUrl/",
        "Upgrade-Insecure-Requests" to "1"
    )

    /** Upper bound on profile/listing pages walked for one URL, so a bad count cannot loop. */
    private val MAX_LISTING_PAGES = 40

    private val PACKER_REGEX = Regex(
        """eval\(function\(p,a,c,k,e,d\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )
    private val PACKER_TOKEN_REGEX = Regex("""\b\w+\b""")
    private val PACKER_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private val HLS_REGEX = Regex("""https?://[^\s"'\\]+\.(?:m3u8|txt)[^\s"'\\]*""")
    private val MP4_REGEX = Regex("""https?://[^\s"'\\]+\.mp4[^\s"'\\]*""")

    private fun reqHeaders(referer: String? = null): Map<String, String> = buildMap {
        put("User-Agent", userAgent)
        put("Accept-Language", "en-US,en;q=0.9")
        if (!referer.isNullOrBlank()) put("Referer", referer)
    }

    // ------------------------------------------------------------- request layer

    private suspend fun throttle() {
        val wait = 700L - (System.currentTimeMillis() - lastRequest)
        if (wait > 0) delay(wait)
        lastRequest = System.currentTimeMillis()
    }

    private fun isRateLimited(text: String): Boolean =
        text.contains("Too Many Requests", ignoreCase = true) ||
            text.contains("Access Restricted", ignoreCase = true) ||
            text.contains("rate limits users", ignoreCase = true) ||
            text.contains("Just a moment...", ignoreCase = true)

    private suspend fun getText(url: String, referer: String? = null): String? {
        var attempt = 0
        while (attempt < 2) {
            throttle()
            val text = try {
                app.get(url, headers = reqHeaders(referer)).text
            } catch (e: Exception) {
                Log.e(name, "request failed $url: ${e.message}")
                return null
            }
            if (!isRateLimited(text)) return text
            if (attempt == 0) delay(6000)
            attempt++
        }
        return null
    }

    private suspend fun getDoc(url: String, referer: String? = null): Document? {
        val now = System.currentTimeMillis()
        synchronized(docCache) {
            docCache[url]?.let { (at, doc) -> if (now - at < docTtl) return doc }
        }
        val body = getText(url, referer) ?: return null
        val doc = runCatching { Jsoup.parse(body, url) }.getOrNull() ?: return null
        synchronized(docCache) { docCache[url] = System.currentTimeMillis() to doc }
        return doc
    }

    private fun pageUrl(url: String, page: Int): String {
        val clean = url.substringBefore("?").substringBefore("#")
            .replace(Regex("""/page/\d+/?$"""), "")
            .trimEnd('/')
        return if (page <= 1) clean else "$clean/page/$page/"
    }

    private fun currentPage(url: String): Int =
        Regex("""/page/(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 1

    private fun hasNextPage(doc: Document, url: String): Boolean {
        if (doc.selectFirst("link[rel=next][href]") != null) return true
        val page = currentPage(url)
        return doc.select("a.page-numbers[href]").any { a ->
            val next = Regex("""/page/(\d+)""").find(a.attr("href"))?.groupValues?.get(1)?.toIntOrNull()
            next != null && next > page
        }
    }

    override val mainPage = mainPageOf(
        "$mainUrl/" to "Latest",
        "$mainUrl/random" to "Random",
        "$mainUrl/most-watched-rank" to "Most Watched",
        "$mainUrl/category/jav-uncensored" to "Uncensored",
        "$mainUrl/category/decensored" to "Decensored",
        "$mainUrl/category/amateur" to "Amateur",
        "$mainUrl/category/idol" to "Idol",
        "$mainUrl/category/english-subbed" to "English Subbed",
        "$mainUrl/tag/married-woman" to "Married",
        "$mainUrl/tag/mature-woman" to "Mature",
        "$mainUrl/tag/big-tits" to "Big Tits",
        "$mainUrl/tag/stepmother" to "Stepmother",
        "$mainUrl/tag/incest" to "Incest",
        "$mainUrl/tag/bukkake" to "Bukkake",
        "$mainUrl/tag/slut" to "Slut",
        "$mainUrl/tag/cowgirl" to "Cowgirl",
        "$mainUrl/tag/nasty" to "Nasty",
        "$mainUrl/tag/hardcore" to "Hardcore",
        "$mainUrl/tag/abuse" to "Abuse",
        "$mainUrl/tag/gal" to "Gal",
        "$mainUrl/tag/black-actor" to "Black",
        "$mainUrl/tag/pantyhose" to "Pantyhose",
        "$mainUrl/tag/prostitutes" to "Prostitutes",
        "$mainUrl/tag/bride" to "Bride",
        "$mainUrl/tag/maid" to "Maid",
        "$mainUrl/tag/gangbang" to "Gangbang",
        "$mainUrl/tag/underwear" to "Underwear"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val dataUrl = request.data
        val isRandom = dataUrl.contains("random", ignoreCase = true)
        val url = when {
            isRandom -> "${mainUrl.removeSuffix("/")}/page/${Random.nextInt(1, 5710)}/"
            page == 1 -> dataUrl
            else -> pageUrl(dataUrl, page)
        }

        Log.d(name, "page=$page url=$url")

        val document = getDoc(url) ?: return newHomePageResponse(request.name, emptyList())
        val items = document.select("div.inside-article, article, div.tabcontent li, .item-list li")
        val home = items.mapNotNull { it.toSearchResponse() }

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = home,
                isHorizontalImages = true
            ),
            hasNext = !isRandom && hasNextPage(document, url)
        )
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val linkElement = this.selectFirst("div.imgg a, h2 a, a")
        val href = fixUrlNull(linkElement?.attr("href")) ?: return null
        if (!href.contains(mainUrl)) return null

        val imgElement = this.selectFirst("img")
        val title = imgElement?.attr("alt")?.trim()?.ifBlank { null }
            ?: linkElement?.attr("title")?.trim()?.ifBlank { null }
            ?: linkElement?.text()?.trim()?.ifBlank { null }
            ?: this.selectFirst("h2")?.text()?.trim()
            ?: return null

        if (title.contains("Advanced search", ignoreCase = true)) return null

        val posterUrl = fixUrlNull(imgElement?.attr("src") ?: imgElement?.attr("data-src"))

        return newMovieSearchResponse(title, href, TvType.NSFW) {
            this.posterUrl = posterUrl
            this.posterHeaders = mainHeaders
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val url = "$mainUrl/page/$page/?s=${URLEncoder.encode(query, "UTF-8")}"
        val document = getDoc(url) ?: return newSearchResponseList(emptyList(), false)
        val items = document.select("div.inside-article, article")
        val results = items.mapNotNull { it.toSearchResponse() }.distinctBy { it.url }

        return newSearchResponseList(results, hasNext = hasNextPage(document, url))
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query, 1).items

    override suspend fun load(url: String): LoadResponse? {
        val clean = url.substringBefore("#")
        return try {
            when {
                isProfileUrl(clean) -> loadProfile(clean)
                isListingUrl(clean) -> loadListing(clean)
                else -> loadMovie(clean)
            }
        } catch (e: Exception) {
            Log.e(name, "load failed for $url: ${e.message}")
            null
        }
    }

    // ----------------------------------------------------------------- movie page

    private suspend fun loadMovie(url: String): LoadResponse? {
        val document = getDoc(url) ?: return null

        val title = document.selectFirst("h1.tit1")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: return null

        val poster = fixUrlNull(
            document.selectFirst("div.large-screenshot img")?.attr("src")
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        )

        val description = document.select("div.wp-content p:not(:has(img))")
            .joinToString(" ") { it.text() }
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifBlank { null }

        val infoContainer = document.selectFirst("div.infometa") ?: document
        val year = infoContainer.selectFirst("li:contains(Release Date)")
            ?.ownText()?.trim()?.substringBefore("-")?.toIntOrNull()
            ?: Regex("""(\d{4})""").find(infoContainer.text())?.groupValues?.get(1)?.toIntOrNull()

        val tags = buildList {
            addAll(document.select("li.w1 a[rel=tag]").map { it.text().trim() })
            addAll(infoContainer.select("a[rel=category tag]").map { it.text().trim() })
            infoContainer.selectFirst("a[href*=/maker/]")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { add("Studio: $it") }
            infoContainer.selectFirst("a[href*=/studio/]")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { add("Label: $it") }
        }.filter { it.isNotEmpty() }.distinct()

        val profileLinks = infoContainer.select("a[href*=/actress/], a[href*=/actor/]")
        val actorNames = profileLinks.map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
        val actors = actorNames.map { Actor(it) }

        val recommendations = mutableListOf<SearchResponse>()
        profileLinks.forEach { link ->
            val profileUrl = fixUrlNull(link.attr("href")) ?: return@forEach
            val profileName = link.text().trim().ifEmpty { return@forEach }
            actressCache[profileName.lowercase()] = profileUrl
            val kind = if (profileUrl.contains("/actress/")) "Actress" else "Actor"
            recommendations.add(
                newTvSeriesSearchResponse("$kind: $profileName", profileUrl, TvType.NSFW) {}
            )
        }

        // "Related videos" tray on the article page.
        document.select("div.javbox div.woo-sc-related-posts li").mapNotNull { li ->
            val anchor = li.selectFirst("a.thumbnail") ?: li.selectFirst("a[href]") ?: return@mapNotNull null
            val href = fixUrlNull(anchor.attr("href")) ?: return@mapNotNull null
            val img = li.selectFirst("img")
            val recTitle = li.selectFirst("a.related-title")?.attr("title")?.trim()?.ifEmpty { null }
                ?: img?.attr("alt")?.trim()?.ifEmpty { null }
                ?: return@mapNotNull null
            newMovieSearchResponse(recTitle, href, TvType.NSFW) {
                this.posterUrl = fixUrlNull(img?.attr("src"))
                this.posterHeaders = mainHeaders
            }
        }.forEach { recommendations.add(it) }

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = poster
            this.posterHeaders = mainHeaders
            this.plot = description
            this.year = year
            this.tags = tags
            this.recommendations = recommendations.distinctBy { it.url }.filter { it.url != url }
            if (actors.isNotEmpty()) addActors(actors)
        }
    }

    // -------------------------------------------------- actress / listing pages

    private suspend fun loadProfile(url: String): LoadResponse? {
        val base = pageUrl(url, 1)
        var page = 1
        var doc = getDoc(base) ?: return null

        val name = doc.select("h1").firstOrNull()?.text()?.trim()
            ?.substringBefore(" (")?.trim()?.ifEmpty { null }
            ?: return null

        val allCards = LinkedHashMap<String, SearchResponse>()
        fun collect(document: Document): Int {
            val before = allCards.size
            document.select("div.inside-article").mapNotNull { it.toSearchResponse() }
                .forEach { allCards.putIfAbsent(it.url, it) }
            return allCards.size - before
        }
        collect(doc)

        while (page < MAX_LISTING_PAGES && hasNextPage(doc, pageUrl(base, page))) {
            page++
            val next = getDoc(pageUrl(base, page)) ?: break
            if (collect(next) == 0) break
            doc = next
        }

        val cards = allCards.values.toList()
        val poster = cards.firstOrNull()?.posterUrl
        val episodes = cards.mapIndexed { index, item ->
            newEpisode(item.url) {
                this.name = item.name
                this.posterUrl = item.posterUrl
                this.episode = index + 1
            }
        }

        val recommendations = mutableListOf<SearchResponse>()
        if (hasNextPage(doc, pageUrl(base, page))) {
            recommendations.add(
                newTvSeriesSearchResponse("Next Page", pageUrl(base, page + 1), TvType.NSFW) {
                    this.posterUrl = poster
                }
            )
        }

        val isActress = url.contains("/actress/")
        return newTvSeriesLoadResponse(name, base, TvType.NSFW, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = "$name · ${cards.size} videos on this page/profile. Tap a video to see all servers and qualities."
            this.tags = listOf(if (isActress) "Actress: $name" else "Actor: $name")
            this.recommendations = recommendations
        }
    }

    private suspend fun loadListing(url: String): LoadResponse? {
        val base = pageUrl(url, 1)
        var page = 1
        var doc = getDoc(base) ?: return null

        val title = doc.select("h1").firstOrNull()?.text()?.trim()?.substringBefore(" (")?.trim()
            ?.ifEmpty { null } ?: "$name"

        val allCards = LinkedHashMap<String, SearchResponse>()
        fun collect(document: Document): Int {
            val before = allCards.size
            document.select("div.inside-article").mapNotNull { it.toSearchResponse() }
                .forEach { allCards.putIfAbsent(it.url, it) }
            return allCards.size - before
        }
        collect(doc)

        while (page < MAX_LISTING_PAGES && hasNextPage(doc, pageUrl(base, page))) {
            page++
            val next = getDoc(pageUrl(base, page)) ?: break
            if (collect(next) == 0) break
            doc = next
        }

        val cards = allCards.values.toList()
        val episodes = cards.mapIndexed { index, item ->
            newEpisode(item.url) {
                this.name = item.name
                this.posterUrl = item.posterUrl
                this.episode = index + 1
            }
        }

        val recommendations = mutableListOf<SearchResponse>()
        if (hasNextPage(doc, pageUrl(base, page))) {
            recommendations.add(
                newTvSeriesSearchResponse("Next Page", pageUrl(base, page + 1), TvType.NSFW) {}
            )
        }

        val tag = when {
            url.contains("/tag/") -> "Tag: ${title.substringAfter("Tag: ")}"
            url.contains("/category/") -> "Category: ${title.substringAfter("Category: ")}"
            url.contains("/maker/") -> "Studio: ${title.substringAfter("Studio: ")}"
            url.contains("/studio/") -> "Label: ${title.substringAfter("Label: ")}"
            else -> null
        }

        return newTvSeriesLoadResponse(title, base, TvType.NSFW, episodes) {
            this.posterUrl = cards.firstOrNull()?.posterUrl
            this.plot = "$title · ${cards.size} videos. Tap a video to see all servers and qualities."
            this.tags = listOfNotNull(tag)
            this.recommendations = recommendations
        }
    }

    // --------------------------------------------------------------- video links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val res = getText(data) ?: return false
        val doc = Jsoup.parse(res, data)

        val buttonNames = doc.select("a.wp-btn-iframe__shortcode[data-localize]")
            .map { it.text().replace(Regex("\\s+"), " ").trim() }

        val iframeMatches = Regex("\"iframe_url\":\"([^\"]*)\"", RegexOption.IGNORE_CASE)
            .findAll(res).toList()
        if (iframeMatches.isEmpty()) return false

        val seen = mutableSetOf<String>()
        val outcomes = LinkedHashMap<String, Boolean>()
        var found = false

        iframeMatches.forEachIndexed { index, match ->
            val label = buttonNames.getOrNull(index)?.ifEmpty { "Server ${index + 1}" } ?: "Server ${index + 1}"
            var serverFound = false
            try {
                val encodedUrl = match.groupValues[1]
                val embedUrl = String(Base64.decode(encodedUrl, Base64.DEFAULT), Charsets.UTF_8).trim()
                Log.d(name, "[$label] Iframe URL: $embedUrl")
                serverFound = resolveServer(label, embedUrl, data, subtitleCallback, seen, callback)
            } catch (e: Exception) {
                Log.d(name, "[$label] failed: ${e.message}")
            }
            outcomes[label] = serverFound
            if (serverFound) found = true
        }

        runCatching {
            subtitleCallback(
                SubtitleFile(
                    url = "$mainUrl/",
                    lang = "Diag: " + outcomes.entries.joinToString(" ") {
                        "${it.key}=${if (it.value) "ok" else "none"}"
                    }
                )
            )
        }
        return found
    }

    private suspend fun resolveServer(
        label: String,
        embedUrl: String,
        pageReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedHtml = getText(embedUrl, pageReferer) ?: return false
        val embedDoc = Jsoup.parse(embedHtml, embedUrl)

        // The "searcho" player hides the real host behind a token div: base/rtype/cid/keys.
        val cfgBase = Regex("""base:\s*['"]([^'"]+)['"]""").find(embedHtml)?.groupValues?.get(1)
        val cfgRtype = Regex("""rtype:\s*['"]([^'"]+)['"]""").find(embedHtml)?.groupValues?.get(1)
        val cfgCid = Regex("""cid:\s*['"]([^'"]+)['"]""").find(embedHtml)?.groupValues?.get(1)
        val cfgKeysRaw = Regex("""keys:\s*\[([^\]]+)\]""").find(embedHtml)?.groupValues?.get(1)

        var target = embedUrl
        var targetHtml = embedHtml

        if (cfgBase != null && cfgRtype != null && cfgCid != null && cfgKeysRaw != null) {
            val keys = Regex("""['"]([^'"]+)['"]""").findAll(cfgKeysRaw).map { it.groupValues[1] }.toList()
            val targetDiv = embedDoc.getElementById(cfgCid)
            val tokenParts = keys.mapNotNull { key -> targetDiv?.attr(key)?.takeIf { it.isNotEmpty() } }
            if (tokenParts.isNotEmpty()) {
                val finalUrl = "${cfgBase.trimEnd('/')}/?$cfgRtype" + "r=" + tokenParts.joinToString("").reversed()
                val resolved = followRedirects(finalUrl, label)
                if (resolved != finalUrl) {
                    target = resolved
                    targetHtml = getText(resolved, embedUrl).orEmpty()
                } else {
                    target = finalUrl
                }
            }
        }

        // Direct playlist/MP4 in the player page.
        val media = extractMedia(targetHtml.ifEmpty { embedHtml })
        if (media.isNotEmpty()) {
            var emitted = false
            media.forEach { url ->
                if (emitMedia(label, url, embedUrl, seen, callback)) emitted = true
            }
            if (emitted) return true
        }

        // Known extractors, on the resolved player and on the original iframe.
        if (tryExtractors(label, target, pageReferer, subtitleCallback, seen, callback)) return true
        if (target != embedUrl && tryExtractors(label, embedUrl, pageReferer, subtitleCallback, seen, callback)) {
            return true
        }

        // Packer-protected players (javclan/filemoon/vidhide style).
        val decoded = unpack(targetHtml) ?: unpack(embedHtml)
        if (decoded != null) {
            val packed = extractMedia(decoded)
            var emitted = false
            packed.forEach { url ->
                if (emitMedia(label, url, embedUrl, seen, callback)) emitted = true
            }
            if (emitted) return true
        }
        return false
    }

    private suspend fun tryExtractors(
        label: String,
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var emitted = false
        try {
            val collected = mutableListOf<ExtractorLink>()
            loadExtractor(url, referer, subtitleCallback) { collected.add(it) }
            collected.forEach { link ->
                if (emitLink(label, link, seen, callback)) emitted = true
            }
        } catch (e: Exception) {
            Log.d(name, "[$label] extractor failed for $url: ${e.message}")
        }
        return emitted
    }

    private fun extractMedia(html: String): List<String> {
        val normalized = html.replace("\\/", "/")
        val hls = HLS_REGEX.findAll(normalized).map { it.value }.toList()
        val mp4 = MP4_REGEX.findAll(normalized).map { it.value }.toList()
        return (hls.sortedBy { url ->
            when {
                url.substringBefore('?').endsWith(".m3u8", true) -> 0
                else -> 1
            }
        } + mp4).distinct()
    }

    private fun unpack(page: String): String? {
        val match = PACKER_REGEX.find(page) ?: return null
        val payload = match.groupValues[1]
        val base = match.groupValues[2].toIntOrNull() ?: return null
        val keys = match.groupValues[4].split('|')
        return PACKER_TOKEN_REGEX.replace(payload) { token ->
            var value = 0
            var valid = token.value.isNotEmpty()
            for (ch in token.value) {
                val index = PACKER_ALPHABET.indexOf(ch)
                if (index < 0) {
                    valid = false
                    break
                }
                value = value * base + index
            }
            if (valid && value < keys.size && keys[value].isNotEmpty()) keys[value] else token.value
        }
    }

    private suspend fun followRedirects(url: String, sourceName: String): String {
        var currentUrl = url
        var redirectCount = 0

        fun resolveUrl(base: String, path: String): String {
            return if (path.startsWith("/")) {
                val uri = URI(base)
                "${uri.scheme}://${uri.host}$path"
            } else path
        }

        while (redirectCount < 10) {
            val res = try {
                app.get(currentUrl, headers = reqHeaders(sourceName), allowRedirects = false)
            } catch (e: Exception) {
                Log.d(name, "[$sourceName] redirect fetch failed: ${e.message}")
                break
            }
            val location = res.headers["location"] ?: res.headers["Location"] ?: res.headers["LOCATION"]

            if (location != null) {
                val nextUrl = resolveUrl(currentUrl, location)
                if (nextUrl == currentUrl) break
                currentUrl = nextUrl
                Log.d(name, "[$sourceName] HTTP Redirect: $currentUrl")
                redirectCount++
                continue
            }

            if (res.code == 200) {
                val jsRedirect = Regex("""window\.location\.href\s*=\s*['"]([^'"]+)['"]""")
                    .find(res.text)?.groupValues?.get(1)
                if (jsRedirect != null) {
                    val nextUrl = resolveUrl(currentUrl, jsRedirect)
                    if (nextUrl == currentUrl) break
                    currentUrl = nextUrl
                    Log.d(name, "[$sourceName] JS Redirect: $currentUrl")
                    redirectCount++
                    continue
                }
            }
            break
        }
        return currentUrl
    }

    private suspend fun emitLink(
        label: String,
        link: ExtractorLink,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val url = link.url
        val referer = link.referer ?: "$mainUrl/"
        val isHls = url.contains(".m3u8") || url.endsWith(".txt") || url.contains("/playlist")
        if (!isHls) {
            return emitRaw(label, label, url, link.type, referer, link.quality, seen, callback, link.headers)
        }
        return emitMedia(label, url, referer, seen, callback, link.headers)
    }

    private suspend fun emitMedia(
        label: String,
        url: String,
        referer: String,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit,
        extraHeaders: Map<String, String>? = null
    ): Boolean {
        if (url.contains(".m3u8") || url.endsWith(".txt") || url.contains("/playlist")) {
            val variants = fetchVariants(url, referer, extraHeaders)
            if (variants.isNotEmpty()) {
                var emitted = false
                variants.forEach { (height, variantUrl) ->
                    if (emitRaw(label, "$label · ${height}p", variantUrl, ExtractorLinkType.M3U8, referer, height, seen, callback, extraHeaders)) {
                        emitted = true
                    }
                }
                if (emitted) return true
            }
            return emitRaw(label, label, url, ExtractorLinkType.M3U8, referer, Qualities.Unknown.value, seen, callback, extraHeaders)
        }
        val type = if (url.contains(".mp4")) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
        return emitRaw(label, label, url, type, referer, Qualities.Unknown.value, seen, callback, extraHeaders)
    }

    private data class ProbeResult(val code: Int, val finalUrl: String?)

    private suspend fun probeMedia(url: String, referer: String?, extraHeaders: Map<String, String>?): ProbeResult {
        return try {
            val headers = reqHeaders(referer).toMutableMap()
            if (extraHeaders != null) headers.putAll(extraHeaders)
            headers["Range"] = "bytes=0-1"
            val res = app.get(url, headers = headers, timeout = 15_000L)
            ProbeResult(res.code, res.url.takeIf { it.startsWith("http") })
        } catch (e: Exception) {
            Log.d(name, "probe failed url=${url.take(120)} error=${e.message}")
            ProbeResult(-1, null)
        }
    }

    private suspend fun emitRaw(
        source: String,
        displayName: String,
        url: String,
        type: ExtractorLinkType,
        referer: String?,
        quality: Int,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit,
        extraHeaders: Map<String, String>? = null
    ): Boolean {
        if (url.isBlank()) return false
        val probe = probeMedia(url, referer, extraHeaders)
        if (probe.code !in 200..299) {
            Log.d(name, "skip unplayable link source=$source status=${probe.code} url=${url.take(120)}")
            return false
        }
        val finalUrl = probe.finalUrl ?: url
        if (!seen.add(finalUrl)) return false
        val link = newExtractorLink(
            source = source,
            name = displayName,
            url = finalUrl,
            type = type
        ) {
            referer?.let { this.referer = it }
            this.quality = quality
            val headers = mutableMapOf<String, String>()
            if (extraHeaders != null) headers.putAll(extraHeaders)
            if (referer != null) headers["Referer"] = referer
            headers["User-Agent"] = userAgent
            headers["Origin"] = mainUrl
            this.headers = headers
        }
        callback.invoke(link)
        return true
    }

    private suspend fun fetchVariants(
        url: String,
        referer: String?,
        extraHeaders: Map<String, String>? = null
    ): List<Pair<Int, String>> {
        return try {
            val headers = reqHeaders(referer).toMutableMap()
            if (extraHeaders != null) headers.putAll(extraHeaders)
            val text = app.get(url, referer = referer, headers = headers).text
            if (!text.contains("#EXT-X-STREAM-INF")) return emptyList()
            val lines = text.lines()
            val result = mutableListOf<Pair<Int, String>>()
            for (index in lines.indices) {
                val line = lines[index]
                if (!line.startsWith("#EXT-X-STREAM-INF")) continue
                val height = Regex("""RESOLUTION=\d+x(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val next = lines.getOrNull(index + 1)?.trim() ?: continue
                if (next.isEmpty() || next.startsWith("#")) continue
                val absolute = if (next.startsWith("http")) next else URI(url).resolve(next).toString()
                result.add(height to absolute)
            }
            result.distinctBy { it.first }.sortedByDescending { it.first }
        } catch (e: Exception) {
            Log.d(name, "variant fetch failed: ${e.message}")
            emptyList()
        }
    }

    // ------------------------------------------------------------------- helpers

    /** "/actress/<slug>/" or "/actor/<slug>/" (not the bare taxonomies). */
    private fun isProfileUrl(url: String): Boolean {
        val path = url.substringBefore("?").substringBefore("#").trimEnd('/')
            .replace(Regex("""/page/\d+$"""), "").trimEnd('/')
        val match = Regex("""/(?:actress|actor)/([^/]+)$""").find(path) ?: return false
        return match.groupValues[1].length > 1
    }

    private fun isListingUrl(url: String): Boolean {
        val path = url.substringBefore("?").substringBefore("#").trimEnd('/')
            .replace(Regex("""/page/\d+$"""), "").trimEnd('/')
        return listOf("/category", "/tag", "/maker", "/studio").any { path.endsWith(it) } ||
            Regex("""/(?:category|tag|maker|studio)/[^/]+$""").matches(path)
    }

    companion object {
        @Volatile
        private var lastRequest = 0L

        private const val docTtl = 5 * 60 * 1000L

        private val docCache = object : LinkedHashMap<String, Pair<Long, Document>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Document>>?) = size > 60
        }

        private val actressCache = mutableMapOf<String, String>()
    }
}
