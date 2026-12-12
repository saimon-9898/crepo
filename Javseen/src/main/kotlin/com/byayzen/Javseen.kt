// ! Bu araç @ByAyzen tarafından | @Cs-GizliKeyif için yazılmıştır.

package com.byayzen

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

class Javseen : MainAPI() {
    override var mainUrl = "https://javseen.tv"
    override var name = "Javseen"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** Upper bound on profile/listing pages walked for one URL, so a bad count cannot loop. */
    private val MAX_PROFILE_PAGES = 40

    private val PACKER_REGEX = Regex(
        """eval\(function\(p,a,c,k,e,d\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )
    private val PACKER_TOKEN_REGEX = Regex("""\b\w+\b""")
    private val PACKER_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private val PACKER_HLS_REGEX = Regex("""https?://[^\s"'\\]+\.(?:m3u8|txt)[^\s"'\\]*""")
    private val PACKER_MP4_REGEX = Regex("""https?://[^\s"'\\]+\.mp4[^\s"'\\]*""")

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
        val body = getText(url, referer) ?: return null
        val doc = runCatching { Jsoup.parse(body, url) }.getOrNull() ?: return null
        synchronized(docCache) { docCache[url] = System.currentTimeMillis() to doc }
        return doc
    }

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

    private fun pageUrl(base: String, page: Int): String {
        if (page <= 1) return base
        return if (base.contains("?")) "$base&page=$page" else "${base.trimEnd('/')}/page/$page/"
    }

    private fun hasNextPage(doc: Document): Boolean {
        return doc.select("ul.pagination a[href]").any { a ->
            val parentDisabled = a.parents().any { it.hasClass("disabled") }
            !a.hasClass("disabled") && !parentDisabled && a.text().trim().contains("Next", ignoreCase = true)
        }
    }

    override val mainPage = mainPageOf(
        "${mainUrl}/recent/" to "Recent Videos",
        "${mainUrl}/jav-censored/" to "Jav Censored",
        "${mainUrl}/solowork/" to "Solowork",
        "${mainUrl}/amateur/" to "Amateur",
        "${mainUrl}/asian/" to "Asian",
        "${mainUrl}/beautiful-girl/" to "Beautiful Girl",
        "${mainUrl}/bbw/" to "BBW",
        "${mainUrl}/married-woman/" to "Married Woman",
        "${mainUrl}/mature-woman/" to "Mature Woman",
        "${mainUrl}/mother/" to "Mother",
        "${mainUrl}/sister/" to "Sister",
        "${mainUrl}/young-wife/" to "Young Wife",
        "${mainUrl}/big-tits/" to "Big Tits",
        "${mainUrl}/breasts/" to "Breasts",
        "${mainUrl}/busty-fetish/" to "Busty Fetish",
        "${mainUrl}/huge-butt/" to "Huge Butt",
        "${mainUrl}/slender/" to "Slender",
        "${mainUrl}/glasses/" to "Glasses",
        "${mainUrl}/cosplay/" to "Cosplay",
        "${mainUrl}/school/" to "School",
        "${mainUrl}/teacher/" to "Teacher",
        "${mainUrl}/drama/" to "Drama",
        "${mainUrl}/documentary/" to "Documentary",
        "${mainUrl}/omnibus/" to "Omnibus",
        "${mainUrl}/planning/" to "Planning",
        "${mainUrl}/creampie/" to "Creampie",
        "${mainUrl}/handjob/" to "Handjob",
        "${mainUrl}/hardcore/" to "Hardcore",
        "${mainUrl}/facials/" to "Facials",
        "${mainUrl}/titty-fuck/" to "Titty Fuck",
        "${mainUrl}/toy/" to "Toy",
        "${mainUrl}/pov/" to "POV",
        "${mainUrl}/cowgirl/" to "Cowgirl",
        "${mainUrl}/kiss/" to "Kiss",
        "${mainUrl}/massage/" to "Massage",
        "${mainUrl}/squirting/" to "Squirting",
        "${mainUrl}/shaved/" to "Shaved",
        "${mainUrl}/lesbian/" to "Lesbian",
        "${mainUrl}/bukkake/" to "Bukkake",
        "${mainUrl}/cuckold/" to "Cuckold",
        "${mainUrl}/debut-production/" to "Debut Production",
        "${mainUrl}/deep-throating/" to "Deep Throating",
        "${mainUrl}/dirty-words/" to "Dirty Words",
        "${mainUrl}/humiliation/" to "Humiliation",
        "${mainUrl}/incest/" to "Incest",
        "${mainUrl}/japan-sex/" to "Japan Sex",
        "${mainUrl}/nampa/" to "Nampa",
        "${mainUrl}/nasty/" to "Nasty",
        "${mainUrl}/promiscuity/" to "Promiscuity",
        "${mainUrl}/prostitutes/" to "Prostitutes",
        "${mainUrl}/mosaic/" to "Mosaic",
        "${mainUrl}/risky-mosaic/" to "Risky Mosaic",
        "$mainUrl/pornstar/" to "Actresses"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data

        // Actress directory: a grid of model cards, paginated as /pornstar/<page>/.
        if (isModelDirectory(data)) {
            val url = if (page <= 1) data else "${data.trimEnd('/')}/$page/"
            val doc = getDoc(url) ?: return newHomePageResponse(request.name, emptyList())
            val models = doc.select("div.model").mapNotNull { it.toModelCard() }
            return newHomePageResponse(
                HomePageList(request.name, models, isHorizontalImages = true),
                hasNext = hasNextPage(doc)
            )
        }

        val baseUrl = data.removeSuffix("/")
        val isRecent = baseUrl.endsWith("/recent")
        val ajaxParam = if (isRecent) "browse_videos" else "category_videos"

        val url = if (page <= 1) "$baseUrl/?ajax=$ajaxParam" else "$baseUrl/$page/?ajax=$ajaxParam"
        val json = getText(url, pageUrl(baseUrl, page)) ?: return newHomePageResponse(request.name, emptyList())
        val listing = AppUtils.tryParseJson<Anamenujson>(json) ?: return newHomePageResponse(request.name, emptyList())
        val document = listing.html?.let { Jsoup.parse(it) } ?: return newHomePageResponse(request.name, emptyList())
        val home = document.select("li[id^=video-]").mapNotNull { it.toMainPageResult() }

        return newHomePageResponse(
            HomePageList(request.name, home, isHorizontalImages = true),
            hasNext = !listing.next_url.isNullOrBlank() || hasNextPage(document)
        )
    }

    private fun Element.toMainPageResult(): SearchResponse? {
        val link = this.selectFirst("a.thumbnail") ?: return null
        val title = link.selectFirst("span.video-title")?.text()?.trim()?.ifEmpty { null }
            ?: link.attr("title").trim().ifEmpty { null }
            ?: return null
        val href = fixUrlNull(link.attr("href")) ?: return null
        val posterUrl = fixUrlNull(link.selectFirst("img")?.attr("src"))

        return newMovieSearchResponse(title, href, TvType.NSFW) {
            this.posterUrl = posterUrl
        }
    }

    private fun Element.toModelCard(): SearchResponse? {
        val anchor = selectFirst("a[href*=/pornstar/]") ?: return null
        val href = anchor.attr("href").trim()
        if (href.isBlank()) return null
        val modelName = selectFirst(".model-title")?.text()?.trim()?.ifEmpty { null }
            ?: anchor.attr("title").trim().ifEmpty { null }
            ?: return null
        val poster = fixUrlNull(selectFirst("img")?.attr("src")?.ifEmpty { null })
        return newTvSeriesSearchResponse(modelName, fixUrl(href), TvType.NSFW) {
            this.posterUrl = poster
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = query.trim()
        if (q.isEmpty()) return newSearchResponseList(emptyList(), false)

        if (q.startsWith("Actress:", ignoreCase = true)) {
            return searchPornstars(q.substringAfter(':').trim(), page)
        }

        val encodedQuery = URLEncoder.encode(q, "UTF-8")
        val url = if (page <= 1) {
            "$mainUrl/search/video/?ajax=search_results&s=$encodedQuery&o=recent"
        } else {
            "$mainUrl/search/video/?ajax=search_results&s=$encodedQuery&o=recent&page=$page"
        }
        val text = getText(url) ?: return newSearchResponseList(emptyList(), false)
        val listing = AppUtils.tryParseJson<Anamenujson>(text)
        val document = listing?.html?.let { Jsoup.parse(it) }
            ?: runCatching { Jsoup.parse(text) }.getOrNull()
            ?: return newSearchResponseList(emptyList(), false)

        val results = document.select("li[id^=video-]").mapNotNull { it.toMainPageResult() }
        return newSearchResponseList(
            results,
            hasNext = !listing?.next_url.isNullOrBlank() || hasNextPage(document)
        )
    }

    private suspend fun searchPornstars(query: String, page: Int): SearchResponseList {
        if (query.isBlank()) return newSearchResponseList(emptyList(), false)
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = if (page <= 1) {
            "$mainUrl/search/pornstar/?s=$encoded"
        } else {
            "$mainUrl/search/pornstar/?s=$encoded&page=$page"
        }
        val doc = getDoc(url) ?: return newSearchResponseList(emptyList(), false)
        val models = doc.select("div.model").mapNotNull { it.toModelCard() }
        models.forEach { model -> pornstarCache[model.name.lowercase()] = model.url }
        return newSearchResponseList(models, hasNextPage(doc))
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query, 1).items

    override suspend fun load(url: String): LoadResponse? {
        val clean = url.substringBefore("#")
        return try {
            when {
                modelSlug(clean) != null -> loadPornstar(clean)
                isModelDirectory(clean) -> loadModelDirectory(clean)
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

        val title = document.selectFirst("h1")?.text()?.trim()?.ifEmpty { null } ?: return null
        val poster = fixUrlNull(document.selectFirst("meta[property=og:image]")?.attr("content"))
        val description = document.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifEmpty { null }

        val contentContainer = document.select("div.content-container")
        val yearText = contentContainer.text()
        val year = Regex("""Release Day: (\d{4})""").find(yearText)?.groupValues?.get(1)?.toIntOrNull()

        val detailBox = document.select("div.col-xs-12.col-sm-6.col-md-8")
        val tags = detailBox.select("a:has(i.fa-th-list)").map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        val actorNames = LinkedHashSet<String>()
        detailBox.select("a[href*='/pornstar/']").forEach { a ->
            val actorName = a.text().trim()
            if (actorName.isNotEmpty()) actorNames.add(actorName)
        }
        // The page only names the performer inside the meta description
        // ("... release 2025-09-15 and pornstar Haruki and ...").
        Regex("""\bpornstar\s+(.+?)\s+and\b""", RegexOption.IGNORE_CASE)
            .find(description.orEmpty())?.groupValues?.get(1)?.let { match ->
                match.split(',', '/', '&')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && it.length < 40 }
                    .forEach { actorNames.add(it) }
            }

        val actors = actorNames.map { Actor(it) }
        val recommendations = mutableListOf<SearchResponse>()

        // Resolve each named performer to her profile and expose it as a tappable card.
        actorNames.take(3).forEach { actorName ->
            val profileUrl = pornstarCache[actorName.lowercase()] ?: run {
                val found = runCatching { searchPornstars(actorName, 1) }.getOrNull()
                    ?.items?.firstOrNull()?.url
                if (found != null) pornstarCache[actorName.lowercase()] = found
                found
            }
            if (profileUrl != null) {
                recommendations.add(
                    newTvSeriesSearchResponse("Actress: $actorName", profileUrl, TvType.NSFW) {}
                )
            }
        }

        document.select("ul.videos.related li").mapNotNull { element ->
            val aTag = element.selectFirst("a.thumbnail") ?: return@mapNotNull null
            val recTitle = aTag.attr("title").ifEmpty { element.selectFirst("span.video-title")?.text().orEmpty() }
                .ifEmpty { return@mapNotNull null }
            val recHref = aTag.attr("href").ifEmpty { return@mapNotNull null }
            val recPoster = element.selectFirst("img")?.attr("src")
            newMovieSearchResponse(recTitle, fixUrl(recHref), TvType.NSFW) {
                this.posterUrl = recPoster
            }
        }.forEach { recommendations.add(it) }

        val duration =
            document.selectFirst("meta[property=og:video:duration]")?.attr("content")?.toIntOrNull()
                ?.let { it / 60 }

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = poster
            this.plot = description
            this.year = year
            this.tags = (tags + actorNames.toList()).distinct()
            this.duration = duration
            if (actors.isNotEmpty()) addActors(actors)
            this.recommendations = recommendations.distinctBy { it.url }.filter { it.url != url }
        }
    }

    // --------------------------------------------------------------- actress pages

    private suspend fun loadPornstar(url: String): LoadResponse? {
        val base = url.substringBefore("?")
        var current = base
        var page = 1
        var doc = getDoc(current) ?: return null

        val name = doc.selectFirst("h1")?.ownText()?.trim()?.ifEmpty { null }
            ?: doc.selectFirst("h1")?.text()?.trim()?.ifEmpty { null }
            ?: return null

        val allCards = LinkedHashMap<String, SearchResponse>()
        fun collect(document: Document): Int {
            val before = allCards.size
            document.select("li[id^=video-]").mapNotNull { it.toMainPageResult() }
                .forEach { allCards.putIfAbsent(it.url, it) }
            return allCards.size - before
        }
        collect(doc)

        while (page < MAX_PROFILE_PAGES && hasNextPage(doc)) {
            page++
            current = "$base?page=$page"
            val next = getDoc(current) ?: break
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
        if (hasNextPage(doc)) {
            recommendations.add(
                newTvSeriesSearchResponse("Next Page", "$base?page=${page + 1}", TvType.NSFW) {
                    this.posterUrl = poster
                }
            )
        }

        return newTvSeriesLoadResponse(name, base, TvType.NSFW, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = "$name · ${cards.size} videos on this profile. Tap a video to see all servers and qualities."
            this.tags = listOf(name)
            this.recommendations = recommendations
        }
    }

    private suspend fun loadModelDirectory(url: String): LoadResponse? {
        val doc = getDoc(url) ?: return null
        val models = doc.select("div.model").mapNotNull { it.toModelCard() } // distinct by href below
            .distinctBy { it.url }

        val recommendations = models.toMutableList()
        if (hasNextPage(doc)) {
            val current = Regex("""/pornstar/(\d+)/?$""").find(url.substringBefore("?"))?.groupValues?.get(1)
                ?.toIntOrNull() ?: 1
            recommendations.add(
                newTvSeriesSearchResponse("Next Page", "${mainUrl}/pornstar/${current + 1}/", TvType.NSFW) {}
            )
        }

        return newTvSeriesLoadResponse("Actresses", url, TvType.NSFW, emptyList()) {
            this.posterUrl = models.firstOrNull()?.posterUrl
            this.plot = "Browse ${models.size} actresses. Tap a card to open her profile."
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
        val pageUrl = data.substringBefore("#")
        val document = getDoc(pageUrl) ?: return false

        // The detail page stores each mirror as base64; some builds wrap them in JSON/HTML.
        val embeds = mutableListOf<String>()
        document.select("button.button_choice_server[data-embed], a.button_choice_server[data-embed]").forEach { element ->
            val encoded = element.attr("data-embed").trim()
            if (encoded.isEmpty()) return@forEach
            val decoded = runCatching {
                String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8).trim()
            }.getOrNull() ?: return@forEach
            if (decoded.startsWith("http")) embeds.add(decoded)
        }
        // The detail page can also ship the mirrors as plain links.
        document.select("a[href*='/e/']").forEach { a ->
            val href = a.attr("href").trim()
            if (href.startsWith("http")) embeds.add(href)
        }
        if (embeds.isEmpty()) return false

        // The player starts the first link it receives and never switches away, so try the
        // servers that usually hand out progressive media before the rest.
        fun hostRank(embed: String): Int = when {
            listOf("dood", "ds2play", "playmogo", "d000d", "doodstream").any { embed.contains(it, true) } -> 0
            listOf("mycloudz", "cloudwish", "vidhide", "filemoon", "streamwish", "luluvdo", "lulustream")
                .any { embed.contains(it, true) } -> 1
            else -> 2
        }

        val seen = mutableSetOf<String>()
        val outcomes = LinkedHashMap<String, String>()
        var found = false

        embeds.distinct().sortedBy { hostRank(it) }.forEachIndexed { index, embed ->
            val host = runCatching { URI(embed).host }.getOrNull() ?: "server"
            val label = "$host #${index + 1}"
            var serverFound = false
            try {
                val collected = mutableListOf<ExtractorLink>()
                val ok = loadExtractor(embed, pageUrl, subtitleCallback) { collected.add(it) }
                collected.forEach { link ->
                    if (emitLink(link.name.ifBlank { label }, link, seen, callback)) serverFound = true
                }
                if (!ok && collected.isNotEmpty()) serverFound = true

                // Unknown or ad-gated embeds: read the iframe and pull a playlist/MP4 or a
                // packer-protected source out of it directly.
                if (!serverFound && resolveFallback(embed, pageUrl, label, seen, callback)) {
                    serverFound = true
                }
            } catch (e: Exception) {
                Log.d(name, "server $label failed: ${e.message}")
            }
            outcomes[label] = if (serverFound) "ok" else "none:p$lastProbeCode"
            if (serverFound) found = true
        }

        runCatching {
            subtitleCallback(
                SubtitleFile(
                    url = "$mainUrl/",
                    lang = "Diag: " + outcomes.entries.joinToString(" ") { "${it.key}=${it.value}" }
                )
            )
        }
        return found
    }

    private suspend fun resolveFallback(
        embed: String,
        referer: String,
        label: String,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val page = getText(embed, referer) ?: return false

        // Dean Edwards packer (filemoon/vidhide style players).
        val decoded = unpack(page)
        val candidates = buildList {
            if (decoded != null) {
                addAll(PACKER_HLS_REGEX.findAll(decoded).map { it.value })
                addAll(PACKER_MP4_REGEX.findAll(decoded).map { it.value })
            }
            addAll(PACKER_HLS_REGEX.findAll(page).map { it.value })
            addAll(PACKER_MP4_REGEX.findAll(page).map { it.value })
        }.distinct()

        if (candidates.isEmpty()) return false
        // Prefer a real .m3u8 over the packer's ".txt" copy, then MP4.
        val ordered = candidates.sortedBy { url ->
            when {
                url.substringBefore('?').endsWith(".m3u8", true) -> 0
                url.substringBefore('?').endsWith(".txt", true) -> 1
                else -> 2
            }
        }
        val origin = runCatching { URI(embed).let { "${it.scheme}://${it.host}" } }.getOrNull() ?: mainUrl
        var emitted = false
        for (url in ordered) {
            val type = if (url.contains(".mp4")) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
            if (emitMedia(label, url, referer, type, origin, seen, callback)) emitted = true
        }
        return emitted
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
        return emitMedia(label, url, referer, ExtractorLinkType.M3U8, null, seen, callback, link.headers)
    }

    private suspend fun emitMedia(
        label: String,
        url: String,
        referer: String,
        type: ExtractorLinkType,
        originHint: String?,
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
        return emitRaw(label, label, url, type, referer, Qualities.Unknown.value, seen, callback, extraHeaders)
    }

    private var lastProbeCode: Int = -999

    private data class ProbeResult(val code: Int, val finalUrl: String?)

    private suspend fun probeMedia(url: String, referer: String?, extraHeaders: Map<String, String>?): ProbeResult {
        return try {
            val headers = reqHeaders(referer).toMutableMap()
            if (extraHeaders != null) headers.putAll(extraHeaders)
            headers["Range"] = "bytes=0-1"
            val res = app.get(url, headers = headers, timeout = 15_000L)
            lastProbeCode = res.code
            ProbeResult(res.code, res.url.takeIf { it.startsWith("http") })
        } catch (e: Exception) {
            lastProbeCode = -1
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

    private fun isModelDirectory(url: String): Boolean {
        val path = url.substringBefore("?").substringBefore("#").removeSuffix("/")
        return path.endsWith("/pornstar") || Regex("""/pornstar/(?:\d+|[a-z])$""").matches(path)
    }

    /** "/pornstar/aika/" -> "aika"; directory/index pages return null. */
    private fun modelSlug(url: String): String? {
        val path = url.substringBefore("?").substringBefore("#").trimEnd('/')
        val match = Regex("""/pornstar/([^/]+)$""").find(path) ?: return null
        val slug = match.groupValues[1]
        if (slug.isEmpty() || slug.all { it.isDigit() } || slug.length == 1) return null
        return slug
    }

    data class Anamenujson(
        val status: Int = 0,
        val html: String? = null,
        val pagination: String? = null,
        val total: Int? = null,
        val next_url: String? = null
    )

    companion object {
        @Volatile
        private var lastRequest = 0L

        private const val docTtl = 5 * 60 * 1000L

        private val docCache = object : LinkedHashMap<String, Pair<Long, Document>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Document>>?) = size > 60
        }

        private val pornstarCache = mutableMapOf<String, String>()
    }
}
