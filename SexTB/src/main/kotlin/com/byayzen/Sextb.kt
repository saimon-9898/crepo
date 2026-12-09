package com.byayzen

import android.util.Log
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import kotlinx.coroutines.delay

class Sextb : MainAPI() {
    override var mainUrl = "https://sextb.net"
    override var name = "SexTB"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    private val mapper = ObjectMapper()

    /** Characters DoodStream's `makePlay()` uses for the random part of a playable URL. */
    private val DOOD_RANDOM_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    /** Upper bound on profile pages walked for one actress, so a bad count cannot loop. */
    private val MAX_PROFILE_PAGES = 40

    /** Dean Edwards' p.a.c.k.e.r, used by the filemoon/vidhide players the site embeds. */
    private val PACKER_REGEX = Regex(
        """eval\(function\(p,a,c,k,e,d\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )
    private val PACKER_TOKEN_REGEX = Regex("""\b\w+\b""")
    private val PACKER_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private val PACKER_HLS_REGEX = Regex("""https?://[^\s"'\\]+\.(?:m3u8|txt)[^\s"'\\]*""")
    private val PACKER_MP4_REGEX = Regex("""https?://[^\s"'\\]+\.mp4[^\s"'\\]*""")

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private fun reqHeaders(referer: String? = null): Map<String, String> = buildMap {
        put("User-Agent", userAgent)
        put("Accept-Language", "en-US,en;q=0.9")
        if (!referer.isNullOrBlank()) put("Referer", referer)
    }

    // The site asks clients not to open many pages at once. Keep one request in
    // flight at a time, spaced out, and back off when it says we are rate limited.
    private suspend fun throttle() {
        val wait = 900L - (System.currentTimeMillis() - lastRequest)
        if (wait > 0) delay(wait)
        lastRequest = System.currentTimeMillis()
    }

    private fun isRateLimited(text: String): Boolean =
        text.contains("Access Restricted", ignoreCase = true) ||
            text.contains("rate limits users", ignoreCase = true)

    private suspend fun getDoc(url: String, referer: String? = null): Document? {
        val now = System.currentTimeMillis()
        synchronized(docCache) {
            docCache[url]?.let { (at, doc) -> if (now - at < docTtl) return doc }
        }
        throttle()
        var text = try {
            app.get(url, headers = reqHeaders(referer)).text
        } catch (e: Exception) {
            Log.e(name, "request failed $url: ${e.message}")
            return null
        }
        if (isRateLimited(text)) {
            // Wait longer, then try once more instead of hammering the site.
            delay(6000)
            throttle()
            text = try {
                app.get(url, headers = reqHeaders(referer)).text
            } catch (e: Exception) {
                Log.e(name, "request failed $url: ${e.message}")
                return null
            }
        }
        val doc = runCatching { org.jsoup.Jsoup.parse(text, url) }.getOrNull() ?: return null
        synchronized(docCache) { docCache[url] = System.currentTimeMillis() to doc }
        return doc
    }

    override var sequentialMainPage = true
    override var sequentialMainPageDelay = 250L
    override var sequentialMainPageScrollDelay = 250L

    override val mainPage = mainPageOf(
        "#section:viewed_day" to "Top Viewed (Day)",
        "$mainUrl/new-releases" to "New Releases",
        "$mainUrl/genre/censored" to "Censored",
        "$mainUrl/genre/uncensored-dc02d84q" to "Uncensored",
        "$mainUrl/genre/uncensored-leaked-8iodxgmu" to "Uncensored Leaked",
        "$mainUrl/genre/subtitle" to "English Subtitle",
        "$mainUrl/genre/amateur-9yvovjqr" to "Amateur",
        "$mainUrl/genre/ltx-encode-s69gd8nr" to "LTX Decensored",
        "$mainUrl/genre/reducing-mosaic-jq0v0jfe" to "Reducing Mosaic",
        "$mainUrl/genre/creampie-3zhce80d" to "Creampie",
        "$mainUrl/genre/big-tits-31o5h91z" to "Big Tits",
        "$mainUrl/genre/blowjob-6w43evzo" to "Blowjob",
        "$mainUrl/genre/masturbation-i3mgrxcr" to "Masturbation",
        "$mainUrl/genre/married-woman-26ac22p3" to "Married Woman",
        "$mainUrl/genre/beautiful-girl-gfj6q48a" to "Beautiful Girl",
        "$mainUrl/genre/av-idol-iehlutfv" to "AV Idol",
        "$mainUrl/genre/cosplay-d5rzeneh" to "Cosplay",
        "$mainUrl/genre/cheating-wife-5t8dbpw4" to "Cheating Wife",
        "$mainUrl/genre/facials-h095hk17" to "Facials",
        "$mainUrl/list-actress" to "Actresses",
        "$mainUrl/list-studios" to "Studios",
        "$mainUrl/list-labels" to "Labels",
        "$mainUrl/list-directors" to "Directors",
        "$mainUrl/list-series" to "Series",
        "$mainUrl/genres" to "All Genres"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val data = request.data
        var hasNext = false
        val items: List<SearchResponse> = when {
            data.startsWith("#section:") -> {
                val id = data.substringAfter("#section:")
                val doc = getDoc(mainUrl) ?: return null
                doc.select("#$id .tray-item").mapNotNull { it.toMovieCard() }
            }

            data.endsWith("/genres") -> {
                val doc = getDoc(data) ?: return null
                doc.select(".gx-item").mapNotNull { it.toEntityCard() }.distinctBy { it.url }
            }

            isEntityList(data) -> {
                val doc = getDoc(pageUrl(data, page)) ?: return null
                hasNext = hasNextPage(doc)
                doc.select(".tray-item-actress, .fav-card, .gx-item").mapNotNull { it.toEntityCard() }.distinctBy { it.url }
            }

            else -> {
                val doc = getDoc(pageUrl(data, page)) ?: return null
                hasNext = hasNextPage(doc)
                doc.select("div.tray-item").mapNotNull { it.toMovieCard() }
            }
        }

        return newHomePageResponse(
            HomePageList(name = request.name, list = items, isHorizontalImages = true),
            hasNext = hasNext
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = query.trim()
        if (q.isEmpty()) return newSearchResponseList(emptyList(), false)

        try {
            // Filter chips produced on actress pages: "<actress> · Genre: Creampie"
            val filtered = Regex("""^(.+?)\s+·\s+(Genre|Studio|Quality|Version|Year|Sort|Page):\s*(.+)$""")
                .find(q)
            if (filtered != null) {
                val actressName = filtered.groupValues[1].trim()
                val key = filtered.groupValues[2]
                val value = filtered.groupValues[3].trim()
                val actressUrl = resolveActressUrl(actressName)
                if (actressUrl != null) {
                    val base = actressUrl.substringBefore("?").substringBefore("#").replace(Regex("""/pg-\d+$"""), "")
                    val params = linkedMapOf(
                        "genre" to "english-subtitle",
                        "studio" to "all",
                        "version" to "all",
                        "quality" to "all",
                        "year" to "all",
                        "sort" to "desc"
                    )
                    when (key) {
                        "Genre" -> {
                            ensureFilterValues()
                            params["genre"] = genreValue(value)
                        }
                        "Studio" -> {
                            ensureFilterValues()
                            params["studio"] = studioValue(value)
                        }
                        "Quality" -> params["quality"] = value.lowercase()
                        "Version" -> params["version"] = versionValue(value)
                        "Year" -> params["year"] = value.lowercase()
                        "Sort" -> params["sort"] = sortValue(value)
                        "Page" -> params["pg"] = value.filter { it.isDigit() }.ifBlank { "1" }
                    }
                    val url = base + "?" + params.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
                    val card = newTvSeriesSearchResponse("$actressName · $key: $value", url, TvType.NSFW) {}
                    return newSearchResponseList(listOf(card), false)
                }
            }

            // Entity chips produced on movie pages: "Studio: Moodyz", "Genre: Big Tits" ...
            val entity = Regex("""^(Genre|Studio|Label|Director|Series):\s*(.+)$""").find(q)
            if (entity != null) {
                val type = entity.groupValues[1]
                val value = entity.groupValues[2].trim()
                if (type == "Genre") {
                    val genreUrl = resolveGenreUrl(value)
                    if (genreUrl != null) return genreResults(genreUrl, page)
                    return newSearchResponseList(emptyList(), false)
                }
                val cards = searchEntities(type, value)
                return newSearchResponseList(cards, false)
            }

            // Plain query -> actresses first (so actor names open the actress profile) + movies.
            if (page <= 1 && isKnownGenre(q)) {
                resolveGenreUrl(q)?.let { return genreResults(it, page) }
            }

            val movies = searchMovies(q, page)
            val actresses = if (page <= 1) searchActresses(q) else emptyList()
            return newSearchResponseList(actresses + movies.first, movies.second)
        } catch (e: Exception) {
            Log.e(name, "search failed: ${e.message}")
            return newSearchResponseList(emptyList(), false)
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val clean = url.substringBefore("#")
        val galleryIndex = Regex("""#gallery=(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull()
        return try {
            when {
                galleryIndex != null -> loadGallery(clean, galleryIndex)
                isActressUrl(clean) -> loadActress(clean)
                isEntityList(clean) -> loadEntityList(clean)
                isListingUrl(clean) -> loadListing(clean)
                else -> loadMovie(clean)
            }
        } catch (e: Exception) {
            Log.e(name, "load failed for $url: ${e.message}")
            null
        }
    }

    // ---------------------------------------------------------------- movie page

    private suspend fun loadMovie(url: String): LoadResponse? {
        val doc = getDoc(url) ?: return null

        val title = doc.selectFirst("h1.film-info-title")?.text()?.replace(Regex("\\s+"), " ")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1")?.text()?.replace(Regex("\\s+"), " ")?.trim()
            ?: return null

        val poster = firstImage(doc.selectFirst("#infomation img"))
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }

        val description = doc.selectFirst("span.full-text-desc")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("span.short-text")?.text()?.trim()
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()

        val info = mutableMapOf<String, String>()
        doc.select("#infomation div.description").forEach { d ->
            val text = d.text().replace(Regex("\\s+"), " ").trim()
            val idx = text.indexOf(':')
            if (idx > 0) {
                val key = text.substring(0, idx).trim().removeSuffix("(s)").removeSuffix("(es)")
                info[key] = text.substring(idx + 1).trim()
            }
        }

        val genreLinks = doc.select("#infomation div.description:has(i.fa-list) a")
        val castLinks = doc.select("#infomation div.description:has(i.fa-users) a")
        val directorLink = doc.selectFirst("#infomation div.description:has(i.fa-user) a")
        val labelLink = doc.selectFirst("#infomation div.description:has(i.fa-tag) a")
        val studioLink = doc.selectFirst("#infomation div.description:has(i.fa-camera) a")

        val genres = genreLinks.map { it.text().trim() }.filter { it.isNotEmpty() }
        val castNames = castLinks.map { it.text().trim() }.filter { it.isNotEmpty() }
        val year = Regex("""(\d{4})""").find(info["Release Date"].orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        val duration = info["Runtimes"]?.replace(Regex("[^0-9]"), "")?.takeIf { it.isNotBlank() }?.toIntOrNull()

        val plot = buildString {
            append("Director: ").append(info["Director"] ?: "-").append('\n')
            append("Label: ").append(info["Label"] ?: "-").append('\n')
            append("Studio: ").append(info["Studio"] ?: "-").append('\n')
            append("Cast: ").append(if (castNames.isEmpty()) "-" else castNames.joinToString(", ")).append('\n')
            append("Genre: ").append(if (genres.isEmpty()) "-" else genres.joinToString(", ")).append('\n')
            append("Quality: ").append(info["Quality"] ?: "-").append('\n')
            append("Release Date: ").append(info["Release Date"] ?: "-").append('\n')
            append("Runtime: ").append(info["Runtimes"]?.replace("minutes", "")?.trim()?.let { "$it minutes" } ?: "-").append('\n')
            append("Added: ").append(info["Added"] ?: "-").append('\n')
            append("Views: ").append(info["Views"] ?: "-")
            if (!description.isNullOrBlank()) {
                append("\n\n").append(description)
            }
        }

        val tags = buildList {
            addAll(genres)
            studioLink?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let { add("Studio: $it") }
            labelLink?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let { add("Label: $it") }
            directorLink?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let { add("Director: $it") }
            addAll(castNames)
        }.distinct()

        val recommendations = mutableListOf<SearchResponse>()

        // Gallery images are exposed as cards; tapping one opens it full-size.
        val gallery = doc.select("#gallery .gallery a[href]").mapNotNull { a ->
            a.attr("href").trim().takeIf { it.startsWith("http") }
        }
        gallery.forEachIndexed { index, image ->
            recommendations.add(
                newMovieSearchResponse(
                    "Gallery ${index + 1}/${gallery.size}",
                    "$url#gallery=$index",
                    TvType.NSFW
                ) { this.posterUrl = image }
            )
        }

        // Actress profiles (tap the actor name card to open the actress page).
        castLinks.forEach { a ->
            val href = a.attr("href").trim()
            val castName = a.text().trim()
            if (href.contains("/actress/") && castName.isNotEmpty()) {
                actressCache[castName.lowercase()] = fixUrl(href)
                recommendations.add(
                    newTvSeriesSearchResponse("Actress: $castName", fixUrl(href), TvType.NSFW) {}
                )
            }
        }

        // Related videos.
        doc.select("div.tray-item").mapNotNull { it.toMovieCard() }
            .filter { it.url != url }
            .distinctBy { it.url }
            .take(20)
            .forEach { recommendations.add(it) }

        val actors = castNames.map { Actor(it) }

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = plot
            this.year = year
            this.duration = duration
            this.tags = tags
            this.recommendations = recommendations
            if (actors.isNotEmpty()) addActors(actors)
        }
    }

    // --------------------------------------------------------------- actress page

    private suspend fun loadActress(url: String): LoadResponse? {
        val finalUrl = normalizeActressUrl(url)
        val doc = getDoc(finalUrl) ?: return null

        val name = doc.selectFirst(".ap-name a")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1.section-heading")?.text()?.removePrefix("Profile")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null

        // Cache under the full and the plain name so tag clicks resolve without a search.
        val pageUrlNoQuery = finalUrl.substringBefore("?").substringBefore("#").replace(Regex("""/pg-\d+$"""), "")
        actressCache[name.lowercase()] = pageUrlNoQuery
        actressCache[name.substringBefore("(").trim().lowercase()] = pageUrlNoQuery

        val image = firstImage(doc.selectFirst(".ap-photo img"))
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }

        val facts = doc.select(".ap-facts > div").mapNotNull { d ->
            val key = d.selectFirst("dt")?.text()?.trim() ?: return@mapNotNull null
            val value = d.selectFirst("dd")?.text()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
            if (value.isEmpty() || value == "—") null else "$key: $value"
        }

        val stats = doc.select(".ap-stat").mapNotNull { s ->
            val value = s.selectFirst("b")?.text()?.trim() ?: return@mapNotNull null
            val label = s.selectFirst("span")?.text()?.trim() ?: return@mapNotNull null
            if (value == "—" || label == "—" || value.isEmpty()) null else "$label: $value"
        }.distinct()

        // Only the "Videos for <name>" tray holds her videos; other trays hold related
        // actresses, ads or cam links that must not become episodes.
        fun videoSection(document: Document): Element? = document.select("section.tray").firstOrNull { sec ->
            val heading = sec.selectFirst(".tray-title .h-text") ?: sec.selectFirst(".tray-title")
            heading?.text()?.trim()?.startsWith("Videos for") == true
        }
        val videoTray = videoSection(doc)
        val allCards = LinkedHashMap<String, SearchResponse>()
        (videoTray ?: doc).select("div.tray-item")
            .mapNotNull { it.toMovieCard() }
            .forEach { allCards.putIfAbsent(it.url, it) }

        // The tray paginates ("Videos for X (381)", 12 per page). Walk every page so the
        // profile lists all her videos and not just the first screen. Filters are query
        // parameters, so a filtered profile paginates through the same loop.
        val totalVideos = videoTray
            ?.let { Regex("""\((\d+)\)""").find(it.text())?.groupValues?.get(1)?.toIntOrNull() }
            ?: 0
        val perPage = allCards.size.coerceAtLeast(1)
        val pageCount = minOf(MAX_PROFILE_PAGES, (totalVideos + perPage - 1) / perPage).coerceAtLeast(1)
        for (page in 2..pageCount) {
            delay(250)
            val pageText = runCatching {
                app.get(pageUrl(finalUrl, page), headers = reqHeaders(finalUrl)).text
            }.getOrNull() ?: break
            if (isRateLimited(pageText)) break
            val section = videoSection(Jsoup.parse(pageText)) ?: break
            var added = 0
            section.select("div.tray-item").mapNotNull { it.toMovieCard() }.forEach { card ->
                if (allCards.putIfAbsent(card.url, card) == null) added++
            }
            if (added == 0) break
        }
        val videoCards = allCards.values.toList()
        val episodes = videoCards.mapIndexed { index, item ->
            newEpisode(item.url) {
                this.name = item.name
                this.posterUrl = item.posterUrl
                this.episode = index + 1
            }
        }

        val params = parseQuery(finalUrl)
        val genreLabel = doc.selectFirst(".genre-picker[data-noun=genres] .genre-picker-label")?.text()?.trim()
        val studioLabel = doc.selectFirst(".genre-picker[data-noun=studios] .genre-picker-label")?.text()?.trim()

        // Tags are prefixed with the actress name so tapping one re-opens her page with
        // that filter applied (search() parses "<name> · Genre: X" back into a filter URL).
        val tags = buildList {
            genreLabel?.takeIf { it.isNotBlank() && it != "All" }?.let { add("$name · Genre: $it") }
            studioLabel?.takeIf { it.isNotBlank() && it != "All" }?.let { add("$name · Studio: $it") }
            params["year"]?.takeIf { it != "all" }?.let { add("$name · Year: $it") }
            params["quality"]?.takeIf { it != "all" }?.let { add("$name · Quality: ${it.uppercase()}") }
            params["version"]?.takeIf { it != "all" }?.let { add("$name · Version: ${versionLabel(it)}") }
            params["sort"]?.takeIf { it != "desc" }?.let { add("$name · Sort: ${sortLabel(it)}") }
            add(name)
        }.distinct()

        val filters = buildActressFilters(finalUrl, doc, image)

        val plot = buildString {
            append((stats + facts).joinToString("\n"))
            if (videoCards.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("Videos: ").append(videoCards.size)
            }
            append("\n\nDefault filter: English Subtitle. Tap any filter below to switch genre, studio, quality, version, year or sorting.")
        }

        return newTvSeriesLoadResponse(name, finalUrl, TvType.NSFW, episodes) {
            this.posterUrl = image
            this.backgroundPosterUrl = image
            this.plot = plot
            this.tags = tags
            this.recommendations = filters
        }
    }

    private fun buildActressFilters(url: String, doc: Document, image: String?): List<SearchResponse> {
        val base = url.substringBefore("?").substringBefore("#").replace(Regex("""/pg-\d+$"""), "")
        val current = parseQuery(url)

        fun build(overrides: Map<String, String>): String {
            val params = linkedMapOf(
                "genre" to (current["genre"] ?: "english-subtitle"),
                "studio" to (current["studio"] ?: "all"),
                "version" to (current["version"] ?: "all"),
                "quality" to (current["quality"] ?: "all"),
                "year" to (current["year"] ?: "all"),
                "sort" to (current["sort"] ?: "desc")
            )
            params.putAll(overrides)
            return base + "?" + params.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
        }

        fun card(label: String, target: String) = newTvSeriesSearchResponse(label, target, TvType.NSFW) {
            this.posterUrl = image
        }

        val filters = mutableListOf<SearchResponse>()
        filters.add(card("English Subtitle", build(mapOf("genre" to "english-subtitle"))))
        filters.add(card("All Genres", build(mapOf("genre" to "all"))))

        // Every genre the site offers for this actress, then the studios.
        doc.select(".genre-picker[data-noun=genres] label.genre-opt input[type=checkbox]")
            .forEach { input ->
                val value = input.attr("value").trim()
                val label = input.attr("data-name").trim().ifBlank { value }
                if (value.isNotEmpty()) filters.add(card("Genre: $label", build(mapOf("genre" to value))))
            }

        doc.select(".genre-picker[data-noun=studios] label.genre-opt input[type=checkbox]")
            .forEach { input ->
                val value = input.attr("value").trim()
                val label = input.attr("data-name").trim().ifBlank { value }
                if (value.isNotEmpty()) filters.add(card("Studio: $label", build(mapOf("studio" to value))))
            }

        // Quality / Version / Year / Sort come from the page's selects, so the filter
        // list always matches what the site currently offers.
        fun selectOptions(selectName: String): List<Pair<String, String>> =
            doc.select("select[name=$selectName] option").mapNotNull { option ->
                val value = option.attr("value").trim()
                if (value.isEmpty() || value == "all") null else value to option.text().trim()
            }

        selectOptions("quality").forEach { (value, label) ->
            filters.add(card("Quality: $label", build(mapOf("quality" to value))))
        }
        selectOptions("version").forEach { (value, label) ->
            filters.add(card("Version: $label", build(mapOf("version" to value))))
        }
        selectOptions("year").forEach { (value, label) ->
            filters.add(card("Year: $label", build(mapOf("year" to value))))
        }
        selectOptions("sort").forEach { (value, label) ->
            filters.add(card("Sort: $label", build(mapOf("sort" to value))))
        }

        if (hasNextPage(doc)) {
            val next = currentPage(url) + 1
            filters.add(card("Next Page", build(mapOf("pg" to next.toString()))))
        }
        return filters
    }

    // -------------------------------------------------------------- entity lists

    private suspend fun loadEntityList(url: String): LoadResponse? {
        val doc = getDoc(url) ?: return null
        val title = doc.selectFirst("h1.section-heading")?.text()?.trim()
            ?: doc.selectFirst("h1")?.text()?.trim()
            ?: return null

        val entities = doc.select(".tray-item-actress, .fav-card, .gx-item").mapNotNull { it.toEntityCard() }.distinctBy { it.url }

        val recommendations = entities.toMutableList()
        if (hasNextPage(doc)) {
            val next = pageUrl(url, currentPage(url) + 1)
            recommendations.add(newTvSeriesSearchResponse("Next Page", next, TvType.NSFW) {})
        }

        return newTvSeriesLoadResponse(title, url, TvType.NSFW, emptyList()) {
            this.posterUrl = entities.firstOrNull()?.posterUrl
            this.plot = "Browse ${entities.size} items. Tap any card to open it."
            this.recommendations = recommendations
        }
    }

    // ------------------------------------------------------------------ listings

    private suspend fun loadListing(url: String): LoadResponse? {
        val doc = getDoc(url) ?: return null
        val title = doc.selectFirst("h1.section-heading")?.text()?.trim()?.substringBefore("(")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1")?.text()?.trim()?.substringBefore("(")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null

        val items = doc.select("div.tray-item").mapNotNull { it.toMovieCard() }.distinctBy { it.url }
        val episodes = items.mapIndexed { index, item ->
            newEpisode(item.url) {
                this.name = item.name
                this.posterUrl = item.posterUrl
                this.episode = index + 1
            }
        }

        val tags = mutableListOf<String>()
        when {
            url.contains("/genre/") -> tags.add("Genre: ${title.substringAfter("JAV Genre ").substringBefore(" (")}")
            url.contains("/studio/") -> tags.add("Studio: ${title.substringAfter("JAV Studio ").substringBefore(" (")}")
            url.contains("/label/") -> tags.add("Label: ${title.substringAfter("JAV Label ").substringBefore(" (")}")
            url.contains("/director/") -> tags.add("Director: ${title.substringAfter("JAV Director ").substringBefore(" (")}")
            url.contains("/series/") -> tags.add("Series: ${title.substringAfter("JAV Series ").substringBefore(" (")}")
        }

        val recommendations = mutableListOf<SearchResponse>()
        if (hasNextPage(doc)) {
            recommendations.add(
                newTvSeriesSearchResponse("Next Page", pageUrl(url, currentPage(url) + 1), TvType.NSFW) {}
            )
        }

        return newTvSeriesLoadResponse(title, url, TvType.NSFW, episodes) {
            this.posterUrl = items.firstOrNull()?.posterUrl
            this.plot = "$title · ${items.size} videos on this page. Tap a video to see all servers, qualities and subtitles."
            this.tags = tags
            this.recommendations = recommendations
        }
    }

    // ------------------------------------------------------------------- gallery

    private suspend fun loadGallery(movieUrl: String, index: Int): LoadResponse? {
        val doc = getDoc(movieUrl) ?: return null
        val images = doc.select("#gallery .gallery a[href]").mapNotNull { a ->
            a.attr("href").trim().takeIf { it.startsWith("http") }
        }
        if (images.isEmpty()) return loadMovie(movieUrl)

        val i = index.coerceIn(0, images.size - 1)
        val title = doc.selectFirst("h1.film-info-title")?.text()?.replace(Regex("\\s+"), " ")?.trim()
            ?: "Gallery"

        val recommendations = mutableListOf<SearchResponse>()
        images.forEachIndexed { n, image ->
            recommendations.add(
                newMovieSearchResponse("Gallery ${n + 1}/${images.size}", "$movieUrl#gallery=$n", TvType.NSFW) {
                    this.posterUrl = image
                }
            )
        }
        doc.select("div.tray-item").mapNotNull { it.toMovieCard() }
            .filter { it.url != movieUrl }
            .distinctBy { it.url }
            .take(10)
            .forEach { recommendations.add(it) }

        return newMovieLoadResponse("$title — Image ${i + 1}/${images.size}", "$movieUrl#gallery=$i", TvType.NSFW, movieUrl) {
            this.posterUrl = images[i]
            this.backgroundPosterUrl = images[i]
            this.plot = "Gallery image ${i + 1} of ${images.size}.\n\nTap another image below to browse the gallery, or press play to watch the video."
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
        throttle()
        val res = app.get(pageUrl, headers = reqHeaders("$mainUrl/"))

        // The post page only carries a stale token and a "watch ping" flag. The working
        // pt/pk pair and the actual server buttons live on the /e/<slug> embed page that
        // the site links as og:video:url, and every POST burns the token it was issued
        // with, so the page has to be fetched again for each server.
        val embedUrl = res.document.selectFirst("meta[property=og:video:url]")
            ?.attr("content")
            ?.takeIf { it.startsWith("http") }
            ?: "$mainUrl/e/" + pageUrl.trimEnd('/').substringAfterLast('/')

        suspend fun fetchEmbed() = runCatching {
            throttle()
            var page = app.get(embedUrl, headers = reqHeaders(pageUrl))
            var attempt = 0
            while (isRateLimited(page.text) && attempt < 2) {
                delay(6000L shl attempt)
                throttle()
                attempt++
                page = app.get(embedUrl, headers = reqHeaders(pageUrl))
            }
            page
        }.getOrNull()

        val embed = fetchEmbed() ?: return false
        val embedDoc = embed.document

        val filmId = Regex("""data-film=["'](\d+)["']""")
            .find(embedDoc.html())?.groupValues?.get(1)
            ?: Regex("""(?:var\s+filmId|"filmId")\s*[=:]\s*["']?(\d+)""")
                .find(res.text)?.groupValues?.get(1)
            ?: return false

        val servers = embedDoc.select(".episode-list button.btn-player").mapNotNull { button ->
            val id = button.attr("data-id").trim()
            if (id.isEmpty() || id == "-1000000") return@mapNotNull null
            if (button.hasClass("vip")) return@mapNotNull null
            val label = button.text().replace(Regex("\\s+"), " ").trim().ifBlank { "Server" }
            label to id
        }
        if (servers.isEmpty()) return false

        // The player starts whichever link arrives first and never switches away from it, so a
        // broken server that resolves early bricks playback even when a later one works. Try the
        // servers that actually serve media first (FL and DD answer; F4 is ad-gated and SW is a
        // JS challenge), and only emit links that respond.
        // DD answers with a plain progressive MP4, which every player handles without a proxy;
        // FL needs an HLS playlist rewrite. Emit the safest server first, since the player starts
        // on the first link it receives.
        val preferred = servers.sortedBy { (label, _) ->
            when {
                label.equals("DD", ignoreCase = true) -> 0
                label.equals("FL", ignoreCase = true) -> 1
                else -> 2
            }
        }

        val tokenRegex = Regex("""(?:__pt|\bpt)\s*=\s*['"]([0-9a-fA-F]{16,})['"]""")
        val keyRegex = Regex("""(?:__pk|\bpk)\s*=\s*['"]([0-9a-fA-F]{16,})['"]""")

        fun playerHeaders(): Map<String, String> = reqHeaders(embedUrl) + mapOf(
            "X-Requested-With" to "XMLHttpRequest",
            "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8",
            "Accept" to "*/*",
            "Origin" to mainUrl
        )

        var found = false
        val seen = mutableSetOf<String>()
        val outcomes = LinkedHashMap<String, Boolean>()

        for ((label, episodeId) in preferred) {
            try {
                // One POST per token: fetch the embed page again so pt/pk are fresh.
                val fresh = fetchEmbed() ?: continue
                val pt = tokenRegex.find(fresh.text)?.groupValues?.get(1) ?: continue
                val pk = keyRegex.find(fresh.text)?.groupValues?.get(1) ?: continue

                var body = app.post(
                    "$mainUrl/ajax/player",
                    headers = playerHeaders(),
                    cookies = fresh.cookies,
                    data = mapOf(
                        "episode" to episodeId,
                        "filmId" to filmId,
                        "pt" to pt,
                        "ts" to ""
                    )
                ).text
                var rateLimitAttempt = 0
                while (isRateLimited(body) && rateLimitAttempt < 2) {
                    delay(6000L shl rateLimitAttempt)
                    throttle()
                    rateLimitAttempt++
                    Log.d(name, "player reply rate limited for $label, retry $rateLimitAttempt")
                    body = app.post(
                        "$mainUrl/ajax/player",
                        headers = playerHeaders(),
                        cookies = fresh.cookies,
                        data = mapOf(
                            "episode" to episodeId,
                            "filmId" to filmId,
                            "pt" to pt,
                            "ts" to ""
                        )
                    ).text
                }

                val node = runCatching { mapper.readTree(body) }.getOrNull() ?: continue
                val encrypted = node.path("player_enc").asText("")

                // The reply is encrypted with the key of the token that was just sent.
                if (encrypted.isBlank()) continue
                val html = decryptPlayer(encrypted, pk)
                val iframe = Regex("""src=\\?["'](https?://[^"'\\\s>]+)""")
                    .find(html)?.groupValues?.get(1)
                    ?.replace("\\/", "/")
                    ?: continue

                var resolved = false
                if (iframe.contains("f4s")) {
                    // F4's player API now rejects non-browser clients with
                    // {"error":"Please disable your ad blocker to watch this video."} (403),
                    // so a miss here is expected; the other servers still resolve.
                    if (resolveF4(iframe, label, embedUrl, seen, callback)) resolved = true
                } else {
                    var serverFound = false
                    val collected = mutableListOf<ExtractorLink>()
                    val ok = loadExtractor(iframe, embedUrl, subtitleCallback) { collected.add(it) }
                    collected.forEach { link ->
                        if (emitLink(label, link, seen, callback)) serverFound = true
                    }
                    if (!ok && collected.isNotEmpty()) serverFound = true
                    // DoodStream clones (playmogo.com and friends) are not matched by the
                    // bundled extractors, so resolve their pass_md5 handshake directly.
                    if (collected.isEmpty() && resolveDood(iframe, label, embedUrl, seen, callback)) {
                        serverFound = true
                    }
                    // filemoon/vidhide players keep their sources behind a packer.
                    if (!serverFound && resolvePacked(iframe, label, embedUrl, seen, callback)) {
                        serverFound = true
                    }
                    if (serverFound) resolved = true
                }
                if (resolved) found = true
                outcomes[label] = resolved
            } catch (e: Exception) {
                Log.d(name, "server $label failed: ${e.message}")
                outcomes[label] = false
            }
        }
        // Expose the per-server outcome where it is visible without a debugger: the subtitle
        // menu shows the track label. Emitted on every call so a half-working run is diagnosable
        // too, not only the total failures.
        runCatching {
            subtitleCallback(
                SubtitleFile(
                    url = "$mainUrl/e/sexTB-diagnostics",
                    lang = "Diag: " + outcomes.entries.joinToString(" ") {
                        "${it.key}=${if (it.value) "ok" else "none"}"
                    }
                )
            )
        }
        return found
    }

    private suspend fun resolveF4(
        iframe: String,
        label: String,
        referer: String,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(iframe, referer = referer, headers = reqHeaders(referer)).document
        val dataApi = doc.selectFirst("div.player-wrap")?.attr("data-api")?.takeIf { it.isNotBlank() }
            ?: Regex("""data-api=["']([^"']+)["']""").find(doc.html())?.groupValues?.get(1)
            ?: return false
        val origin = URI(iframe).let { "${it.scheme}://${it.host}" }
        val api = "$origin$dataApi?ab=0&ad=0&r=${enc("$mainUrl/")}&w=1"
        val json = app.get(api, referer = iframe, headers = reqHeaders(iframe)).text
        val src = runCatching { mapper.readTree(json).path("src").asText("") }.getOrNull()
        if (src.isNullOrBlank()) return false

        val variants = fetchVariants(src, "$origin/", mapOf("Origin" to origin))
        var emitted = false
        if (variants.isNotEmpty()) {
            variants.forEach { (height, url) ->
                if (emitRaw(label, "$label · ${height}p", url, ExtractorLinkType.M3U8, "$origin/", height, seen, callback)) emitted = true
            }
        } else if (emitRaw(label, label, src, ExtractorLinkType.M3U8, "$origin/", Qualities.Unknown.value, seen, callback)) {
            emitted = true
        }
        return emitted
    }

    /**
     * Resolves the filemoon/vidhide-style players the site embeds (ryderjet.com and its
     * rotating domains). They ship a `jwplayer` setup whose sources are hidden behind
     * Dean Edwards' p.a.c.k.e.r, so the URLs are not in the markup at all and the bundled
     * extractors do not match the domain. Decode the packer and emit the real playlist.
     */
    private suspend fun resolvePacked(
        iframe: String,
        label: String,
        referer: String,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            throttle()
            val page = app.get(iframe, referer = referer, headers = reqHeaders(referer)).text
            if (!page.contains("eval(function(p,a,c,k,e,d)")) return false
            val match = PACKER_REGEX.find(page) ?: return false
            val payload = match.groupValues[1]
            val base = match.groupValues[2].toIntOrNull() ?: return false
            val keys = match.groupValues[4].split('|')
            val decoded = PACKER_TOKEN_REGEX.replace(payload) { token ->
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
            val hls = PACKER_HLS_REGEX.findAll(decoded).map { it.value }.toList()
            val mp4 = PACKER_MP4_REGEX.findAll(decoded).map { it.value }.toList()
            // The packer usually holds both a ".txt" master and a real ".m3u8" one. A playlist
            // without a standard suffix is misdetected by most players (and needs a rewriting
            // proxy), so take the ".m3u8" form when the player offers it.
            val candidates = hls.sortedBy { url ->
                when {
                    url.substringBefore('?').endsWith(".m3u8", ignoreCase = true) -> 0
                    else -> 1
                }
            } + mp4
            val url = candidates.firstOrNull() ?: return false
            val origin = URI(iframe).let { "${it.scheme}://${it.host}" }
            val type = if (url.contains(".mp4")) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
            if (type == ExtractorLinkType.M3U8) {
                // A master playlist hides the real renditions; publish the renditions instead so
                // the player gets a plain, unambiguous HLS URL with a known quality.
                val variants = runCatching { fetchVariants(url, "$origin/") }.getOrElse { emptyList() }
                if (variants.isNotEmpty()) {
                    var emitted = false
                    variants.forEach { (height, variantUrl) ->
                        if (emitRaw(
                                label,
                                "$label · ${height}p",
                                variantUrl,
                                ExtractorLinkType.M3U8,
                                "$origin/",
                                height,
                                seen,
                                callback
                            )
                        ) emitted = true
                    }
                    if (emitted) return true
                }
            }
            emitRaw(
                label,
                label,
                url,
                type,
                "$origin/",
                Qualities.Unknown.value,
                seen,
                callback
            )
        } catch (e: Exception) {
            Log.d(name, "packed resolve failed: ${e.message}")
            false
        }
    }

    /**
     * Resolves one of the DoodStream clones the site embeds (playmogo.com, and the whole
     * dood/ds2play family). They expose a `/pass_md5/<id>/<token>` endpoint that returns a
     * CDN base path; the playable file is that base plus a random suffix and the token,
     * exactly like the player page builds it in `makePlay()`.
     */
    private suspend fun resolveDood(
        iframe: String,
        label: String,
        referer: String,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            throttle()
            val page = app.get(iframe, referer = referer, headers = reqHeaders(referer)).text
            val passPath = Regex("""/pass_md5/[^"'\s)\\]+""").find(page)?.value ?: return false
            val origin = URI(iframe).let { "${it.scheme}://${it.host}" }
            val playToken = passPath.substringAfterLast('/')
            throttle()
            val base = app.get(
                "$origin$passPath",
                referer = iframe,
                headers = reqHeaders(iframe) + mapOf(
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "*/*"
                )
            ).text.trim()
            if (!base.startsWith("http")) return false
            val random = (1..10)
                .map { DOOD_RANDOM_CHARS.random() }
                .joinToString("")
            val url = base + random + "?token=" + playToken + "&expiry=" + System.currentTimeMillis()
            emitRaw(
                label,
                label,
                url,
                ExtractorLinkType.VIDEO,
                "$origin/",
                Qualities.Unknown.value,
                seen,
                callback
            )
        } catch (e: Exception) {
            Log.d(name, "dood resolve failed: ${e.message}")
            false
        }
    }

    private suspend fun emitLink(
        label: String,
        link: ExtractorLink,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val url = link.url
        val isHls = url.contains(".m3u8") || url.endsWith(".txt") || url.contains("/playlist")
        if (isHls) {
            val variants = fetchVariants(url, link.referer, link.headers)
            if (variants.isNotEmpty()) {
                var emitted = false
                variants.forEach { (height, variantUrl) ->
                    if (emitRaw(
                            label,
                            "$label · ${height}p",
                            variantUrl,
                            ExtractorLinkType.M3U8,
                            link.referer,
                            height,
                            seen,
                            callback,
                            link.headers
                        )
                    ) emitted = true
                }
                if (emitted) return true
            }
        }
        val kind = if (isHls) ExtractorLinkType.M3U8 else link.type
        val suffix = if (isHls) label else "${link.name}"
        return emitRaw(label, "$label · $suffix", url, kind, link.referer, link.quality, seen, callback, link.headers)
    }

    /**
     * Cheap ranged request that decides whether [url] is actually servable. Extractor output is
     * not trustworthy on this site: several players answer an iframe but hand out a playlist
     * that is gone, and the app starts the first link it receives and never retries.
     */
    private suspend fun probeMedia(
        url: String,
        referer: String?,
        extraHeaders: Map<String, String>?
    ): Int {
        return try {
            val headers = reqHeaders(referer).toMutableMap()
            extraHeaders?.let { headers.putAll(it) }
            headers["Range"] = "bytes=0-1"
            app.get(url, headers = headers, timeout = 15_000L).code
        } catch (e: Exception) {
            Log.d(name, "probe failed url=${url.take(120)} error=${e.message}")
            -1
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
        val status = probeMedia(url, referer, extraHeaders)
        if (status !in 200..299) {
            Log.d(name, "skip unplayable link source=$source status=$status url=${url.take(120)}")
            return false
        }
        if (!seen.add(url)) return false
        val link = newExtractorLink(
            source = source,
            name = displayName,
            url = url,
            type = type
        ) {
            referer?.let { this.referer = it }
            this.quality = quality
            val headers = mutableMapOf<String, String>()
            if (extraHeaders != null) headers.putAll(extraHeaders)
            if (referer != null) headers["Referer"] = referer
            if (headers.isNotEmpty()) this.headers = headers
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

    private fun decryptPlayer(encoded: String, key: String): String {
        return try {
            val decoded = base64Decode(encoded)
            val result = StringBuilder()
            for (i in decoded.indices) {
                result.append(((decoded[i].code and 0xFF) xor key[i % key.length].code).toChar())
            }
            result.toString()
        } catch (e: Exception) {
            Log.d(name, "decrypt failed: ${e.message}")
            ""
        }
    }

    // -------------------------------------------------------------------- search

    private suspend fun searchMovies(query: String, page: Int): Pair<List<SearchResponse>, Boolean> {
        throttle()
        var response = app.post(
            "$mainUrl/ajax/search",
            headers = reqHeaders("$mainUrl/") + mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8"
            ),
            data = mapOf("q" to query, "page" to page.toString())
        )
        if (isRateLimited(response.text)) {
            delay(6000)
            throttle()
            response = app.post(
                "$mainUrl/ajax/search",
                headers = reqHeaders("$mainUrl/") + mapOf(
                    "X-Requested-With" to "XMLHttpRequest",
                    "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8"
                ),
                data = mapOf("q" to query, "page" to page.toString())
            )
        }

        val root = mapper.readTree(response.text)
        val hits = root.path("hits")
        val totalPages = root.path("totalPages").asInt(1)
        val items = hits.elements().asSequence().mapNotNull { node ->
            val code = node.path("code").asText("")
            if (code.isBlank()) return@mapNotNull null
            val title = node.path("name").asText(code).ifBlank { code }
            val poster = node.path("poster").asText("").ifBlank {
                node.path("_formatted").path("poster").asText("")
            }.replace("\\/", "/")
            newMovieSearchResponse(title, "$mainUrl/$code", TvType.NSFW) {
                this.posterUrl = poster.takeIf { it.isNotBlank() }
            }
        }.toList()

        return items to (page < totalPages)
    }

    private suspend fun searchActresses(query: String): List<SearchResponse> {
        return try {
            val doc = getDoc("$mainUrl/search/actress/${enc(query)}") ?: return emptyList()
            doc.select(".tray-item-actress").mapNotNull { el ->
                val card = el.toEntityCard() ?: return@mapNotNull null
                actressCache[card.name.lowercase()] = card.url
                card
            }
        } catch (e: Exception) {
            Log.d(name, "actress search failed: ${e.message}")
            emptyList()
        }
    }

    private suspend fun searchEntities(type: String, query: String): List<SearchResponse> {
        val path = when (type) {
            "Studio" -> "studio"
            "Label" -> "label"
            "Director" -> "director"
            "Series" -> "series"
            else -> return emptyList()
        }
        return try {
            val doc = getDoc("$mainUrl/search/$path/${enc(query)}") ?: return emptyList()
            doc.select(".fav-card, .tray-item-actress").mapNotNull { it.toEntityCard() }.distinctBy { it.url }
        } catch (e: Exception) {
            Log.d(name, "entity search failed: ${e.message}")
            emptyList()
        }
    }

    private suspend fun genreResults(genreUrl: String, page: Int): SearchResponseList {
        val doc = getDoc(pageUrl(genreUrl, page)) ?: return newSearchResponseList(emptyList(), false)
        val items = doc.select("div.tray-item").mapNotNull { it.toMovieCard() }
        return newSearchResponseList(items, hasNextPage(doc))
    }

    private suspend fun resolveGenreUrl(name: String): String? {
        val key = name.trim().lowercase()
        ensureGenreIndex()
        genreIndex?.get(key)?.let { return it }
        ensureFilterValues()
        val value = genreValues?.get(key) ?: key.replace(" ", "-")
        if (value.isBlank()) return null
        return "$mainUrl/genre/$value"
    }

    private suspend fun isKnownGenre(name: String): Boolean {
        ensureGenreIndex()
        return genreIndex?.containsKey(name.trim().lowercase()) == true
    }

    private suspend fun resolveActressUrl(name: String): String? {
        val full = name.trim()
        val plain = full.substringBefore("(").trim()
        actressCache[full.lowercase()]?.let { return it }
        actressCache[plain.lowercase()]?.let { return it }
        val results = searchActresses(plain)
        results.firstOrNull()?.let { return it.url }
        return null
    }

    private suspend fun ensureGenreIndex() {
        if (genreIndex != null) return
        try {
            val doc = getDoc("$mainUrl/genres") ?: return
            // The popular tiles are anchors (.gx-tile.gx-item); the full A-Z list are
            // li.gx-item wrappers. Both carry a genre link and a display name.
            genreIndex = doc.select(".gx-item").mapNotNull { el ->
                val anchor = if (el.tagName() == "a") el else el.selectFirst("a[href*=/genre/]") ?: return@mapNotNull null
                val label = el.selectFirst(".gx-tile-text b")?.text()?.trim()
                    ?: el.selectFirst("span")?.text()?.trim()
                    ?: el.attr("data-name").trim()
                if (label.isEmpty()) return@mapNotNull null
                label.lowercase() to fixUrl(anchor.attr("href"))
            }.toMap()
        } catch (e: Exception) {
            Log.d(name, "genre index failed: ${e.message}")
        }
    }

    private suspend fun ensureFilterValues() {
        if (genreValues != null && studioValues != null) return
        try {
            val doc = getDoc("$mainUrl/genre/censored") ?: return
            if (genreValues == null) {
                genreValues = doc.select(".genre-picker[data-noun=genres] label.genre-opt input[type=checkbox]")
                    .mapNotNull { input ->
                        val value = input.attr("value").trim()
                        val label = input.attr("data-name").trim()
                        if (value.isEmpty() || label.isEmpty()) null else label.lowercase() to value
                    }.toMap()
            }
            if (studioValues == null) {
                studioValues = doc.select(".genre-picker[data-noun=studios] label.genre-opt input[type=checkbox]")
                    .mapNotNull { input ->
                        val value = input.attr("value").trim()
                        val label = input.attr("data-name").trim()
                        if (value.isEmpty() || label.isEmpty()) null else label.lowercase() to value
                    }.toMap()
            }
        } catch (e: Exception) {
            Log.d(name, "filter values failed: ${e.message}")
        }
    }

    private fun genreValue(raw: String): String {
        val key = raw.trim().lowercase()
        return genreValues?.get(key) ?: key.replace(" ", "-")
    }

    private fun studioValue(raw: String): String {
        val key = raw.trim().lowercase()
        return studioValues?.get(key) ?: key.replace(" ", "-")
    }

    private fun sortValue(raw: String): String = when (raw.trim().lowercase()) {
        "last updated" -> "desc"
        "new release", "releases" -> "release"
        "most viewed", "viewed" -> "viewed"
        "most liked", "liked" -> "liked"
        "most favorite", "favorite" -> "favorite"
        else -> raw.trim().lowercase()
    }

    private fun sortLabel(value: String): String = when (value) {
        "desc" -> "Last Updated"
        "release" -> "New Release"
        "viewed" -> "Most Viewed"
        "liked" -> "Most Liked"
        "favorite" -> "Most Favorite"
        else -> value
    }

    private fun versionValue(raw: String): String = when (raw.trim().lowercase()) {
        "english subtitle", "sub" -> "sub"
        "ltx decensored", "ltx" -> "ltx"
        "reducing mosaic", "rm" -> "rm"
        "original" -> "original"
        else -> raw.trim().lowercase().replace(" ", "-")
    }

    private fun versionLabel(value: String): String = when (value) {
        "sub" -> "English Subtitle"
        "ltx" -> "LTX Decensored"
        "rm" -> "Reducing Mosaic"
        "original" -> "Original"
        else -> value.replace('-', ' ').replaceFirstChar { c -> c.uppercase() }
    }

    // ------------------------------------------------------------------- parsing

    private fun Element.toMovieCard(): SearchResponse? {
        if (hasClass("ad-card") || selectFirst(".ad-card, .ad-card-free") != null) return null
        val anchor = selectFirst("a[href]") ?: return null
        val href = anchor.attr("href").trim()
        if (!href.startsWith("/")) return null
        if (href.startsWith("/advertise") || href.startsWith("/search") || href.startsWith("/genre") ||
            href.startsWith("/actress") || href.startsWith("/studio") || href.startsWith("/label") ||
            href.startsWith("/director") || href.startsWith("/series") || href.startsWith("/user") ||
            href.startsWith("/private") || href.startsWith("/playlists") || href.startsWith("/list-") ||
            href.startsWith("/top") || href.startsWith("/new-releases") || href.startsWith("/missing-cast") ||
            href.startsWith("/genres") || href.startsWith("/image-search")
        ) return null

        val title = selectFirst(".tray-item-title")?.text()?.replace(Regex("\\s+"), " ")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: anchor.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null

        val poster = firstImage(selectFirst("img"))
        val quality = if (selectFirst(".tray-item-quality .hd") != null) SearchQuality.HD else null

        return newMovieSearchResponse(title, fixUrl(href), TvType.NSFW) {
            this.posterUrl = poster
            if (quality != null) this.quality = quality
        }
    }

    private fun Element.toEntityCard(): SearchResponse? {
        if (hasClass("tray-item-actress")) {
            val anchor = selectFirst("a[href*=/actress/]") ?: return null
            val name = selectFirst(".tray-item-actress-title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: anchor.attr("title").trim().takeIf { it.isNotEmpty() }
                ?: return null
            val poster = firstImage(selectFirst("img"))
            return newTvSeriesSearchResponse(name, fixUrl(anchor.attr("href")), TvType.NSFW) {
                this.posterUrl = poster
            }
        }

        // .fav-card wraps the link; a.gx-tile / li.gx-item may be the link itself.
        val anchor = when {
            tagName() == "a" && hasAttr("href") -> this
            else -> selectFirst("a.fav-card-link") ?: selectFirst("a[href]") ?: return null
        }
        val href = anchor.attr("href").trim()
        if (!href.startsWith("/")) return null
        val name = selectFirst(".fav-card-name")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: selectFirst(".gx-tile-text b")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: selectFirst("span")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: anchor.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val poster = firstImage(selectFirst("img"))
        return newTvSeriesSearchResponse(name, fixUrl(href), TvType.NSFW) {
            this.posterUrl = poster
        }
    }

    private fun firstImage(img: Element?): String? {
        if (img == null) return null
        val raw = img.attr("data-src").ifBlank { img.attr("src") }.trim()
        if (raw.isBlank() || raw.contains("default-cover") || raw.contains("default-actor") || raw.startsWith("/blank")) return null
        return fixUrl(raw)
    }

    // ------------------------------------------------------------------- helpers

    private fun isActressUrl(url: String) = url.contains("/actress/")

    private fun isEntityList(url: String): Boolean {
        val path = url.substringAfter("$mainUrl/").substringBefore("?").trimEnd('/')
        return path == "list-actress" || path == "list-studios" || path == "list-labels" ||
            path == "list-directors" || path == "list-series" || path == "genres"
    }

    private fun isListingUrl(url: String): Boolean {
        val path = url.substringAfter("$mainUrl/").substringBefore("?").substringBefore("#")
        return path.startsWith("genre/") || path.startsWith("studio/") || path.startsWith("label/") ||
            path.startsWith("director/") || path.startsWith("series/") ||
            path == "new-releases" || path.startsWith("top")
    }

    private fun normalizeActressUrl(url: String): String {
        if (!url.contains("/actress/")) return url
        val base = url.substringBefore("?").substringBefore("#")
        val query = parseQuery(url)
        val params = linkedMapOf(
            "genre" to (query["genre"] ?: "english-subtitle"),
            "studio" to (query["studio"] ?: "all"),
            "version" to (query["version"] ?: "all"),
            "quality" to (query["quality"] ?: "all"),
            "year" to (query["year"] ?: "all"),
            "sort" to (query["sort"] ?: "desc")
        )
        query["pg"]?.let { params["pg"] = it }
        return base + "?" + params.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
    }

    private fun pageUrl(url: String, page: Int): String {
        if (page <= 1) return url
        return if (url.contains("?")) "$url&pg=$page" else "${url.trimEnd('/')}/pg-$page"
    }

    private fun currentPage(url: String): Int {
        Regex("""[?&]pg=(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        Regex("""/pg-(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return 1
    }

    private fun hasNextPage(doc: Document): Boolean {
        val current = doc.selectFirst("ul.pagination a.current")?.text()?.trim()?.toIntOrNull() ?: 1
        return doc.select("ul.pagination a[href]").any { a ->
            val href = a.attr("href")
            val pageNumber = Regex("""/pg-(\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""[?&]pg=(\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
            pageNumber != null && pageNumber > current
        }
    }

    private fun parseQuery(url: String): Map<String, String> {
        val query = url.substringAfter("?", "").substringBefore("#")
        if (query.isBlank()) return emptyMap()
        return query.split("&").mapNotNull { part ->
            val key = part.substringBefore("=").trim()
            if (key.isEmpty()) return@mapNotNull null
            key to part.substringAfter("=", "").trim()
        }.toMap()
    }

    private fun enc(value: String): String = try {
        URLEncoder.encode(value, "UTF-8")
    } catch (e: Exception) {
        value
    }

    companion object {
        @Volatile
        private var lastRequest = 0L

        private const val docTtl = 5 * 60 * 1000L

        // Small LRU of fetched pages so repeated entry points (sections, tags,
        // re-opened pages) never download the same page twice.
        private val docCache = object : LinkedHashMap<String, Pair<Long, Document>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Document>>?) = size > 60
        }

        @Volatile
        private var genreIndex: Map<String, String>? = null

        @Volatile
        private var genreValues: Map<String, String>? = null

        @Volatile
        private var studioValues: Map<String, String>? = null

        private val actressCache = mutableMapOf<String, String>()
    }
}
