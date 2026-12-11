// ! Bu araç @ByAyzen tarafından | @Cs-GizliKeyif için yazılmıştır.

package com.byayzen

import android.util.Log
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.delay
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

class Javtiful : MainAPI() {
    override var mainUrl              = "https://javtiful.com"
    override var name                 = "Javtiful"
    override val hasMainPage          = true
    override var lang                 = "en"
    override val hasQuickSearch       = false
    override val supportedTypes       = setOf(TvType.NSFW)
    override val vpnStatus            = VPNStatus.MightBeNeeded

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** Upper bound on profile/listing pages walked for one URL, so a bad count cannot loop. */
    private val MAX_LISTING_PAGES = 40

    private fun reqHeaders(referer: String? = null): Map<String, String> = buildMap {
        put("User-Agent", userAgent)
        put("Accept-Language", "en-US,en;q=0.9")
        if (!referer.isNullOrBlank()) put("Referer", referer)
    }

    // ------------------------------------------------------------- request layer

    /**
     * Keep one page request in flight and spaced out. The site is a normal Laravel app
     * rather than a rate-limit wall, but a profile walk fires dozens of requests.
     */
    private suspend fun throttle() {
        val wait = 600L - (System.currentTimeMillis() - lastRequest)
        if (wait > 0) delay(wait)
        lastRequest = System.currentTimeMillis()
    }

    private fun isRateLimited(text: String): Boolean {
        val lower = text.lowercase()
        val realContent = Regex("""<h1[ >]""").containsMatchIn(text) ||
            lower.contains("video-card") || lower.contains("inside-article") || lower.contains("wp-content")
        if (realContent) return false
        return lower.contains("too many requests") ||
            lower.contains("access restricted") ||
            lower.contains("rate limits users") ||
            lower.contains("just a moment...") ||
            lower.contains("cf-browser-verification") ||
            lower.contains("challenge-platform")
    }

    private suspend fun getDoc(url: String, referer: String? = null): Document? {
        val now = System.currentTimeMillis()
        synchronized(docCache) {
            docCache[url]?.let { (at, doc) -> if (now - at < docTtl) return doc }
        }
        var body: String? = null
        var attempt = 0
        while (attempt < 2) {
            throttle()
            body = try {
                app.get(url, headers = reqHeaders(referer)).text
            } catch (e: Exception) {
                Log.e(name, "request failed $url: ${e.message}")
                null
            }
            if (body == null) return null
            if (!isRateLimited(body)) break
            if (attempt == 0) delay(6000)
            attempt++
        }
        val text = body ?: return null
        if (isRateLimited(text)) return null
        val doc = runCatching { Jsoup.parse(text, url) }.getOrNull() ?: return null
        synchronized(docCache) { docCache[url] = System.currentTimeMillis() to doc }
        return doc
    }

    override val mainPage = mainPageOf(
        "$mainUrl/videos" to "Newest",
        "$mainUrl/videos?sort=most_viewed" to "Most Viewed",
        "$mainUrl/videos?sort=top_rated" to "Top Rated",
        "$mainUrl/category/chinese-av" to "Chinese AV",
        "$mainUrl/category/mature-woman" to "Mature Woman",
        "$mainUrl/category/amateur" to "Amateur",
        "$mainUrl/category/beautiful-girl" to "Beautiful Girl",
        "$mainUrl/category/married-woman" to "Married Woman",
        "$mainUrl/category/big-tits" to "Big Tits",
        "$mainUrl/category/school-girls" to "School Girls",
        "$mainUrl/category/drama" to "Drama",
        "$mainUrl/category/affair" to "Affair",
        "$mainUrl/category/office-lady" to "Office Lady",
        "$mainUrl/category/female-student" to "Female Student",
        "$mainUrl/category/cosplay" to "Cosplay",
        "$mainUrl/category/female-teacher" to "Female Teacher",
        "$mainUrl/category/milf" to "Milf",
        "$mainUrl/category/nurse" to "Nurse",
        "$mainUrl/category/female-boss" to "Female Boss",
        "$mainUrl/category/sister-in-law" to "Sister-in-law",
        "$mainUrl/category/female-investigator" to "Female Investigator",
        "$mainUrl/category/housekeeper" to "Housekeeper",
        "$mainUrl/category/hypnosis" to "Hypnosis",
        "$mainUrl/category/bbw" to "BBW"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = pageUrl(request.data, page)
        val document = getDoc(url) ?: return newHomePageResponse(request.name, emptyList())
        val home = document.select("article.video-card, div.video-card").mapNotNull { it.toSearchResponse() }

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = home,
                isHorizontalImages = true
            ),
            hasNext = hasNextPage(document)
        )
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        if (this.hasClass("video-card--partner") || this.hasClass("video-card--script")) return null

        val titleLink = this.selectFirst("a.video-card__title")
            ?: this.selectFirst("a.video-card__thumbnail")
            ?: return null
        val title = titleLink.text().trim().ifEmpty {
            this.selectFirst("img")?.attr("alt")?.trim().orEmpty()
        }.ifEmpty { return null }
        val href = fixUrlNull(titleLink.attr("href").ifEmpty { return null }) ?: return null

        if (!href.startsWith(mainUrl) && !href.startsWith("/")) return null
        if (!href.contains("/video/")) return null

        val img = this.selectFirst("img")
        val posterUrl = fixUrlNull(
            img?.attr("data-front-lazy-current-src")?.ifEmpty { null }
                ?: img?.attr("data-front-lazy-src")?.ifEmpty { null }
                ?: img?.attr("src")?.ifEmpty { null }
        )

        return newMovieSearchResponse(title, href, TvType.NSFW) {
            this.posterUrl = posterUrl
            this.posterHeaders = mapOf("Referer" to "$mainUrl/", "User-Agent" to userAgent)
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isEmpty()) return newSearchResponseList(emptyList(), false)
        val url = if (page <= 1) {
            "$mainUrl/search?q=$q"
        } else {
            "$mainUrl/search?page=$page&q=$q"
        }

        val document = getDoc(url) ?: return newSearchResponseList(emptyList(), false)
        val searchResults = document.select("article.video-card, div.video-card").mapNotNull { it.toSearchResponse() }

        return newSearchResponseList(searchResults.distinctBy { it.url }, hasNext = hasNextPage(document))
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun load(url: String): LoadResponse? {
        val clean = url.substringBefore("#")
        return try {
            when {
                clean.contains("/actress/") -> loadActress(clean)
                clean.contains("/category/") || clean.contains("/videos") -> loadListing(clean)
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
        val title = document.selectFirst("div.watch-title h1")?.text()?.trim()?.ifEmpty { null }
            ?: document.selectFirst("h1")?.text()?.trim()?.ifEmpty { null }
            ?: return null

        val poster = fixUrlNull(
            document.selectFirst("video#front-player")?.attr("data-poster")?.ifEmpty { null }
                ?: document.selectFirst("video#front-player")?.attr("poster")?.ifEmpty { null }
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.ifEmpty { null }
        )

        val description = document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.ifEmpty { null }

        val datetime = document.selectFirst("div.watch-detail:contains(Added on) time")?.attr("datetime")?.ifEmpty { null }
        val year = datetime?.split("-")?.firstOrNull()?.toIntOrNull()

        val tags = document.select("div.watch-detail:contains(Tags) a, div.watch-detail:contains(Categories) a")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        val actorEntries = document.select("a.watch-actor-card").mapNotNull { el ->
            val actorName = el.selectFirst("span")?.text()?.trim()?.ifEmpty { null } ?: return@mapNotNull null
            val actorImg = fixUrlNull(el.selectFirst("img")?.attr("src")?.ifEmpty { null })
            val actorUrl = fixUrlNull(el.attr("href").ifEmpty { null })
            if (actorUrl != null && actorUrl.contains("/actress/")) {
                actressCache[actorName.lowercase()] = actorUrl
            }
            Triple(actorName, actorImg, actorUrl)
        }
        val actorList = actorEntries.map { ActorData(Actor(it.first, it.second)) }

        val recommendations = mutableListOf<SearchResponse>()
        document.select("div.related-grid article.video-card, div.related-grid div.video-card")
            .mapNotNull { it.toSearchResponse() }
            .forEach { recommendations.add(it) }

        // Actresses are exposed as profile cards so tapping a name lists all her videos.
        actorEntries.forEach { (actorName, actorImg, actorUrl) ->
            if (actorUrl == null) return@forEach
            recommendations.add(
                newTvSeriesSearchResponse("Actress: $actorName", actorUrl, TvType.NSFW) {
                    this.posterUrl = actorImg
                }
            )
        }

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = poster
            this.posterHeaders = mapOf("Referer" to "$mainUrl/", "User-Agent" to userAgent)
            this.plot = description
            this.year = year
            this.tags = (tags + actorEntries.map { it.first }).distinct()
            this.actors = actorList
            this.recommendations = recommendations.distinctBy { it.url }.filter { it.url != url }
        }
    }

    // --------------------------------------------------------------- actress page

    private suspend fun loadActress(url: String): LoadResponse? {
        var current = url
        var page = 1
        var doc = getDoc(current) ?: return null

        val name = doc.selectFirst("h1")?.text()?.trim()?.ifEmpty { null }
            ?: doc.selectFirst(".profile-header h1")?.text()?.trim()?.ifEmpty { null }
            ?: return null

        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifEmpty { null }
                ?: doc.selectFirst(".profile-summary img")?.attr("src")?.ifEmpty { null }
        )

        val allCards = LinkedHashMap<String, SearchResponse>()
        fun collect(document: Document): Int {
            val before = allCards.size
            document.select("div.video-card, article.video-card")
                .mapNotNull { it.toSearchResponse() }
                .forEach { allCards.putIfAbsent(it.url, it) }
            return allCards.size - before
        }
        collect(doc)

        while (page < MAX_LISTING_PAGES && hasNextPage(doc)) {
            page++
            current = pageUrl(url, page)
            val next = getDoc(current) ?: break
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
        if (hasNextPage(doc)) {
            recommendations.add(
                newTvSeriesSearchResponse("Next Page", pageUrl(url, page + 1), TvType.NSFW) {
                    this.posterUrl = poster
                }
            )
        }

        return newTvSeriesLoadResponse(name, url, TvType.NSFW, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.posterHeaders = mapOf("Referer" to "$mainUrl/", "User-Agent" to userAgent)
            this.plot = "$name · ${cards.size} videos on this profile. Tap a video to see all servers and qualities."
            this.tags = listOf(name)
            this.recommendations = recommendations
        }
    }

    // ------------------------------------------------------------------- listings

    private suspend fun loadListing(url: String): LoadResponse? {
        var current = url
        var page = 1
        var doc = getDoc(current) ?: return null

        val title = doc.selectFirst("h1")?.text()?.trim()?.ifEmpty { null } ?: "Javtiful"

        val allCards = LinkedHashMap<String, SearchResponse>()
        fun collect(document: Document): Int {
            val before = allCards.size
            document.select("article.video-card, div.video-card")
                .mapNotNull { it.toSearchResponse() }
                .forEach { allCards.putIfAbsent(it.url, it) }
            return allCards.size - before
        }
        collect(doc)

        while (page < MAX_LISTING_PAGES && hasNextPage(doc)) {
            page++
            current = pageUrl(url, page)
            val next = getDoc(current) ?: break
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
        if (hasNextPage(doc)) {
            recommendations.add(
                newTvSeriesSearchResponse("Next Page", pageUrl(url, page + 1), TvType.NSFW) {}
            )
        }

        return newTvSeriesLoadResponse(title, url, TvType.NSFW, episodes) {
            this.posterUrl = cards.firstOrNull()?.posterUrl
            this.plot = "$title · ${cards.size} videos. Tap a video to see all servers and qualities."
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
        val document = getDoc(data) ?: return false
        val scriptContent = document.selectFirst("script#watch-config")?.data()?.ifEmpty { null }
            ?: document.selectFirst("script#watch-config")?.html()?.ifEmpty { null }
            ?: return false

        val watchConfig = AppUtils.tryParseJson<WatchConfig>(scriptContent) ?: return false
        val playback = watchConfig.playback ?: return false
        // The page only ships the ticket; the player script derives the endpoint from the id.
        val endpoint = playback.endpoint?.ifEmpty { null }
            ?: watchConfig.videoId?.let { "/video/$it/playback" }
            ?: return false
        val ticket = playback.ticket?.ifEmpty { null } ?: return false

        val playbackUrl = fixUrl(endpoint)

        var postText: String? = null
        var postAttempt = 0
        while (postAttempt < 2) {
            throttle()
            postText = try {
                app.post(
                    url = playbackUrl,
                    data = mapOf("ticket" to ticket),
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Accept" to "application/json",
                        "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                        "X-Requested-With" to "XMLHttpRequest",
                        "Referer" to data,
                        "Origin" to mainUrl
                    )
                ).text
            } catch (e: Exception) {
                Log.e(name, "playback request failed: ${e.message}")
                null
            }
            if (postText == null) return false
            if (!isRateLimited(postText!!)) break
            if (postAttempt == 0) delay(6000)
            postAttempt++
        }

        val body = postText ?: return false
        if (isRateLimited(body)) return false
        val playbackResponse = AppUtils.tryParseJson<PlaybackResponse>(body) ?: return false
        val sources = playbackResponse.sources ?: return false

        val seen = mutableSetOf<String>()
        val outcomes = LinkedHashMap<String, Boolean>()
        var found = false

        sources.forEachIndexed { index, source ->
            val label = source.label?.trim()?.ifEmpty { null } ?: "Server ${index + 1}"
            var serverFound = false
            val candidates = listOfNotNull(
                source.src?.ifEmpty { null }?.let { it to false },
                source.fallbackSrc?.ifEmpty { null }?.let { it to true }
            )
            candidates.forEach { (raw, isBackup) ->
                val src = fixUrlNull(raw) ?: return@forEach
                val nameForLink = if (isBackup) "$name · $label Backup" else "$name · $label"
                if (emitMedia(nameForLink, src, data, source.size, seen, callback)) serverFound = true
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

    private suspend fun emitMedia(
        label: String,
        url: String,
        referer: String,
        quality: Int?,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val isHls = url.contains(".m3u8") || url.endsWith(".txt") || url.contains("/playlist")
        if (isHls) {
            val variants = fetchVariants(url, referer)
            if (variants.isNotEmpty()) {
                var emitted = false
                variants.forEach { (height, variantUrl) ->
                    if (emitRaw(label, "$label · ${height}p", variantUrl, ExtractorLinkType.M3U8, referer, height, seen, callback)) {
                        emitted = true
                    }
                }
                if (emitted) return true
            }
            return emitRaw(label, label, url, ExtractorLinkType.M3U8, referer, quality ?: Qualities.Unknown.value, seen, callback)
        }
        val kind = ExtractorLinkType.VIDEO
        return emitRaw(label, label, url, kind, referer, quality ?: Qualities.Unknown.value, seen, callback)
    }

    /**
     * Cheap ranged request that decides whether [url] is actually servable. Extractor output is
     * not trustworthy: several players answer an iframe but hand out a playlist that is gone,
     * and the app starts the first link it receives and never retries.
     */
    private data class ProbeResult(val code: Int, val finalUrl: String?)

    private suspend fun probeMedia(url: String, referer: String?): ProbeResult {
        return try {
            val headers = reqHeaders(referer).toMutableMap()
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
        val probe = probeMedia(url, referer)
        if (probe.code !in 200..299) {
            Log.d(name, "skip unplayable link source=$source status=${probe.code} url=${url.take(120)}")
            return false
        }
        // Playback URLs often 302 to the CDN; emit the resolved target so the player
        // does not have to repeat the handshake.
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

    private suspend fun fetchVariants(url: String, referer: String?): List<Pair<Int, String>> {
        return try {
            val text = app.get(url, referer = referer, headers = reqHeaders(referer)).text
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

    private fun pageUrl(url: String, page: Int): String {
        if (page <= 1) return url
        return if (url.contains("?")) "$url&page=$page" else "${url.trimEnd('/')}?page=$page"
    }

    private fun hasNextPage(document: Document): Boolean {
        return document.selectFirst("nav.pagination a.pagination__link:contains(Next):not(.is-disabled)") != null ||
            document.select("nav.pagination a.pagination__link").any { a ->
                !a.hasClass("is-disabled") && a.text().trim().equals("Next", ignoreCase = true)
            }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WatchConfig(
        @JsonProperty("videoId")  val videoId: Int? = null,
        @JsonProperty("playback") val playback: PlaybackInfo? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class PlaybackInfo(
        @JsonProperty("endpoint") val endpoint: String? = null,
        @JsonProperty("ticket")   val ticket: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class PlaybackResponse(
        @JsonProperty("success")        val success: Boolean? = null,
        @JsonProperty("sources")        val sources: List<PlaybackSource>? = null,
        @JsonProperty("defaultQuality") val defaultQuality: Int? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class PlaybackSource(
        @JsonProperty("src")         val src: String? = null,
        @JsonProperty("type")        val type: String? = null,
        @JsonProperty("fallbackSrc") val fallbackSrc: String? = null,
        @JsonProperty("size")        val size: Int? = null,
        @JsonProperty("label")       val label: String? = null
    )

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
