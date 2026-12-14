package com.kraptor

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import kotlinx.coroutines.delay

class WowXXX : MainAPI() {
    override var mainUrl = "https://www.wowxxx.to"
    override var name = "WowXXX"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)
    override var sequentialMainPage = true

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private fun reqHeaders(referer: String? = null): Map<String, String> = buildMap {
        put("User-Agent", userAgent)
        put("Accept-Language", "en-US,en;q=0.9")
        if (!referer.isNullOrBlank()) put("Referer", referer)
    }

    private suspend fun getDoc(url: String, referer: String? = null): Document? {
        return try {
            app.get(url, referer = referer ?: "$mainUrl/", headers = reqHeaders(referer)).document
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------ routing

    private enum class Kind { VIDEO, MODEL, CATEGORY, SITE, NETWORK, MODELS_DIR, SITES_DIR, CATEGORIES_DIR, OTHER }

    private data class Route(
        val kind: Kind,
        val slug: String? = null,
        val categorySlug: String? = null,
        val sortSlug: String? = null
    )

    private fun segmentsOf(url: String): List<String> {
        val path = url.substringAfter(mainUrl)
            .substringBefore("?")
            .substringBefore("#")
            .trim('/')
        return if (path.isBlank()) emptyList() else path.split("/").filter { it.isNotBlank() }
    }

    private fun parseRoute(url: String): Route {
        val seg = segmentsOf(url)
        if (seg.isEmpty()) return Route(Kind.OTHER)
        fun tail(rest: List<String>): Pair<String?, String?> {
            var cat: String? = null
            var sort: String? = null
            for (s in rest) {
                when {
                    s.all { it.isDigit() } -> Unit
                    s in SORT_SLUGS -> sort = s
                    cat == null -> cat = s
                }
            }
            return cat to sort
        }
        return when (seg[0]) {
            "videos" -> Route(Kind.VIDEO)
            "models" -> {
                if (seg.size < 2) return Route(Kind.MODELS_DIR)
                val s1 = seg[1]
                if (s1.all { it.isDigit() } || s1 in MODEL_DIR_SORTS) return Route(Kind.MODELS_DIR)
                val (cat, sort) = tail(seg.drop(2))
                Route(Kind.MODEL, s1, cat, sort)
            }
            "sites" -> {
                if (seg.size < 2) return Route(Kind.SITES_DIR)
                val s1 = seg[1]
                if (s1.all { it.isDigit() } || s1 in SITE_DIR_SORTS) return Route(Kind.SITES_DIR)
                val (_, sort) = tail(seg.drop(2))
                Route(Kind.SITE, s1, null, sort)
            }
            "networks" -> {
                if (seg.size < 2) return Route(Kind.OTHER)
                val (_, sort) = tail(seg.drop(2))
                Route(Kind.NETWORK, seg[1], null, sort)
            }
            "categories" -> {
                if (seg.size < 2) return Route(Kind.CATEGORIES_DIR)
                // Note: numeric segments here are real category slugs ("50+", "69"), not pages.
                val s1 = seg[1]
                val (_, sort) = tail(seg.drop(2))
                Route(Kind.CATEGORY, s1, null, sort)
            }
            else -> Route(Kind.OTHER)
        }
    }

    // ------------------------------------------------------------------ main page

    override val mainPage = mainPageOf(
        "$mainUrl/latest-updates/" to "Latest",
        "$mainUrl/top-rated/" to "Top Rated",
        "$mainUrl/most-popular/" to "Most Viewed",
        "$mainUrl/models/" to "Pornstars",
        "$mainUrl/sites/" to "Sites",
        "$mainUrl/categories/" to "Categories",
        "#networks" to "Networks"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val data = request.data
        return try {
            when {
                data == "#networks" -> {
                    val doc = getDoc(mainUrl) ?: return null
                    val items = doc.select("a.sites__item[href*=/networks/]")
                        .filter { !it.hasClass("sites__all") }
                        .mapNotNull { a ->
                            val label = a.text().trim()
                            val href = fixUrl(a.attr("href").trim()).takeIf { it.isNotBlank() } ?: return@mapNotNull null
                            if (label.isBlank()) return@mapNotNull null
                            cacheEntity(label, href)
                            newMovieSearchResponse(label, href, TvType.NSFW) {}
                        }
                        .distinctBy { it.url }
                    newHomePageResponse(HomePageList(request.name, items, isHorizontalImages = true), hasNext = false)
                }
                else -> {
                    val route = parseRoute(data)
                    val doc = getDoc(pageUrl(data, page)) ?: return null
                    val items: List<SearchResponse>
                    val hasNext: Boolean
                    when (route.kind) {
                        Kind.MODELS_DIR -> {
                            items = doc.modelDirCards()
                            hasNext = hasNextPage(doc)
                        }
                        Kind.SITES_DIR -> {
                            items = doc.siteDirCards()
                            hasNext = hasNextPage(doc)
                        }
                        Kind.CATEGORIES_DIR -> {
                            items = doc.categoryDirCards()
                            hasNext = false
                        }
                        else -> {
                            items = doc.videoCards()
                            hasNext = if (doc.selectFirst(".pagination") != null) hasNextPage(doc)
                            else items.isNotEmpty()
                        }
                    }
                    newHomePageResponse(HomePageList(request.name, items, isHorizontalImages = true), hasNext = hasNext)
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------ search

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = query.trim()
        if (q.isEmpty()) return newSearchResponseList(emptyList(), false)
        return try {
            // Filter chips emitted on listing pages: "<Name> · Category: POV", "<Name> · Sort: Latest", "<Name> · Page: 2"
            val filtered = Regex("""^(.+?)\s+·\s+(Category|Sort|Page):\s*(.+)$""").find(q)
            if (filtered != null) {
                val entityName = filtered.groupValues[1].trim()
                val key = filtered.groupValues[2]
                val value = filtered.groupValues[3].trim()
                val target = resolveFilteredUrl(entityName, key, value)
                if (target != null) {
                    cacheLast(entityName, target)
                    val card = newMovieSearchResponse(q, target, TvType.NSFW) {}
                    return newSearchResponseList(listOf(card), false)
                }
            }

            // Entity chips emitted on video/listing pages: "Model: X", "Channel: X", "Network: X", "Category: X"
            val entity = Regex("""^(Model|Channel|Site|Network|Category):\s*(.+)$""").find(q)
            if (entity != null) {
                val url = resolvePrefixedUrl(entity.groupValues[1], entity.groupValues[2].trim())
                val card = newMovieSearchResponse(q, url, TvType.NSFW) {}
                return newSearchResponseList(listOf(card), false)
            }

            // Plain query: listing-page tags are short plain labels (chip/sort names),
            // so resolve them against the most recently loaded listing first, then
            // globally: exact category -> category page; exact entity -> entity page.
            contextualCard(q)?.let { return newSearchResponseList(listOf(it), false) }
            ensureCategoryIndex()
            val categoryUrl = synchronized(cacheLock) { categoryIndex?.get(q.lowercase()) }
            if (categoryUrl != null) {
                val doc = getDoc(pageUrl(categoryUrl, page))
                val items = doc?.videoCards() ?: emptyList()
                return newSearchResponseList(items, doc?.let { hasNextPage(it) } ?: false)
            }
            val entityCards = if (page <= 1) plainEntityCards(q) else emptyList()
            val enc = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
            val base = "$mainUrl/search/$enc/relevance/"
            val url = if (page <= 1) base else "$base$page/"
            val doc = getDoc(url)
            val videos = doc?.videoCards() ?: emptyList()
            val items = (entityCards + videos).distinctBy { it.url }
            newSearchResponseList(items, doc?.let { hasNextPage(it) } ?: false)
        } catch (e: Exception) {
            newSearchResponseList(emptyList(), false)
        }
    }

    /**
     * Short plain chip/sort tags are scoped by the listing page the user is on
     * (set in loadListing, cleared by video/directory loads). E.g. plain "Facial"
     * while viewing a model page -> /models/<slug>/facial/[sort]/, preserving sort.
     */
    private suspend fun contextualCard(q: String): SearchResponse? {
        val ctx = lastListing ?: return null
        val slug = ctx.slug ?: return null
        val ql = q.lowercase()
        fun card(url: String): SearchResponse {
            cacheLast(q, url)
            return newMovieSearchResponse(q, url, TvType.NSFW) {}
        }
        val sortSlug = if (ql in SORT_LABELS) sortSlugForLabel(q) else null
        return when (ctx.kind) {
            Kind.MODEL -> {
                val sortPart = ctx.sortSlug?.let { "$it/" } ?: ""
                when {
                    ql == "all videos" -> card("$mainUrl/models/$slug/$sortPart")
                    ql in ctx.chipLabels -> card("$mainUrl/models/$slug/${slugify(q)}/$sortPart")
                    sortSlug != null -> card(
                        "$mainUrl/models/$slug/" +
                            (ctx.categorySlug?.let { "$it/" } ?: "") + "$sortSlug/"
                    )
                    else -> null
                }
            }
            Kind.SITE -> when {
                ql in ctx.chipLabels -> {
                    val s = slugify(q)
                    val flat = s.replace("-", "")
                    (cachedEntity(q) ?: probeUrl(
                        listOf("sites/$s", "sites/$s-com", "sites/$flat", "sites/$flat-com")
                    ))?.let { card(it) }
                }
                sortSlug != null -> card("$mainUrl/sites/$slug/$sortSlug/")
                else -> null
            }
            Kind.NETWORK -> when {
                ql in ctx.chipLabels -> {
                    val s = slugify(q)
                    val flat = s.replace("-", "")
                    (cachedEntity(q) ?: probeUrl(
                        listOf("sites/$s", "sites/$s-com", "sites/$flat", "sites/$flat-com")
                    ))?.let { card(it) }
                }
                sortSlug != null -> card("$mainUrl/networks/$slug/$sortSlug/")
                else -> null
            }
            Kind.CATEGORY -> if (sortSlug != null) card("$mainUrl/categories/$slug/$sortSlug/") else null
            else -> null
        }
    }

    private suspend fun resolveSlugUrl(section: String, slug: String): String? {
        if (slug.isBlank()) return null
        val url = "$mainUrl/$section/$slug/"
        val doc = getDoc(url) ?: return null
        return if (isNotFound(doc)) null else url
    }

    /** First candidate path that serves a real page; misses are remembered for this session. */
    private suspend fun probeUrl(candidates: List<String>): String? {
        for (c in candidates.distinct()) {
            val seenMiss = synchronized(cacheLock) { c in probeMisses }
            if (seenMiss) continue
            val url = "$mainUrl/$c/"
            val doc = getDoc(url)
            if (doc != null && !isNotFound(doc)) return url
            synchronized(cacheLock) { probeMisses.add(c) }
        }
        return null
    }

    private suspend fun plainEntityCards(q: String): List<SearchResponse> {
        val slug = slugify(q)
        if (slug.isBlank()) return emptyList()
        val flat = slug.replace("-", "")
        fun cached(section: String) = cachedEntity(q)?.takeIf { it.contains("/$section/") }
        val url = cached("models") ?: probeUrl(listOf("models/$slug"))
            ?: cached("sites") ?: probeUrl(listOf("sites/$slug", "sites/$slug-com", "sites/$flat", "sites/$flat-com"))
            ?: cached("networks") ?: probeUrl(listOf("networks/$slug", "networks/$slug-com", "networks/$flat-com", "networks/$flat"))
            ?: return emptyList()
        cacheEntity(q, url)
        return listOf(newMovieSearchResponse(q, url, TvType.NSFW) {})
    }

    private suspend fun ensureCategoryIndex() {
        if (synchronized(cacheLock) { categoryIndex } != null) return
        try {
            val doc = getDoc("$mainUrl/categories/") ?: return
            val map = doc.categoryDirCards().associate { it.name.trim().lowercase() to it.url }
            synchronized(cacheLock) { categoryIndex = map }
        } catch (e: Exception) {
            // Plain category taps then fall back to slug probing / text search.
        }
    }

    private suspend fun resolvePrefixedUrl(prefix: String, nameValue: String): String {
        cachedEntity(nameValue)?.let { return it }
        val slug = slugify(nameValue)
        val flat = slug.replace("-", "")
        val candidates = when (prefix) {
            "Model" -> listOf("models/$slug")
            "Channel", "Site" -> listOf("sites/$slug", "sites/$slug-com", "sites/$flat", "sites/$flat-com")
            "Network" -> listOf("networks/$slug", "networks/$slug-com", "networks/$flat-com", "networks/$flat")
            "Category" -> listOf("categories/$slug")
            else -> listOf(slug)
        }.distinct()
        for (c in candidates) {
            val url = "$mainUrl/$c/"
            val doc = getDoc(url)
            if (doc != null && !isNotFound(doc)) {
                cacheEntity(nameValue, url)
                return url
            }
        }
        val fallback = candidates.firstOrNull() ?: slug
        val url = "$mainUrl/$fallback/"
        cacheEntity(nameValue, url)
        return url
    }

    private suspend fun resolveEntityUrl(name: String): String? {
        cachedEntity(name)?.let { return it }
        val slug = slugify(name)
        val flat = slug.replace("-", "")
        val candidates = listOf(
            "models/$slug", "sites/$slug", "networks/$slug", "networks/$slug-com",
            "networks/$flat-com", "categories/$slug", "sites/$slug-com", "sites/$flat-com"
        ).distinct()
        for (c in candidates) {
            val url = "$mainUrl/$c/"
            val doc = getDoc(url)
            if (doc != null && !isNotFound(doc)) {
                cacheEntity(name, url)
                cacheLast(name, url)
                return url
            }
        }
        return "$mainUrl/models/$slug/"
    }

    private suspend fun resolveFilteredUrl(entityName: String, key: String, value: String): String? {
        val entityUrl = resolveEntityUrl(entityName) ?: return null
        val last = cachedLast(entityName) ?: entityUrl
        val route = parseRoute(last)
        val slug = route.slug ?: segmentsOf(entityUrl).getOrNull(1) ?: return null
        val sort = sortSlugForLabel(value)
        fun build(cat: String?, sortSlug: String?, pageNum: Int?): String {
            val sb = StringBuilder()
            sb.append(mainUrl)
            when (route.kind) {
                Kind.MODEL -> {
                    sb.append("/models/").append(slug).append("/")
                    cat?.let { sb.append(it).append("/") }
                    sortSlug?.let { sb.append(it).append("/") }
                }
                Kind.SITE -> sb.append("/sites/").append(slug).append("/").append(sortSlug?.let { "$it/" } ?: "")
                Kind.NETWORK -> sb.append("/networks/").append(slug).append("/").append(sortSlug?.let { "$it/" } ?: "")
                Kind.CATEGORY -> sb.append("/categories/").append(slug).append("/").append(sortSlug?.let { "$it/" } ?: "")
                else -> sb.append("/").append(slug).append("/")
            }
            if (pageNum != null && pageNum > 1) sb.append(pageNum).append("/")
            return sb.toString()
        }
        return when (key) {
            "Category" -> {
                val catSlug = slugify(value)
                when (route.kind) {
                    Kind.MODEL -> build(
                        if (value.equals("All Videos", ignoreCase = true)) null else catSlug,
                        route.sortSlug, null
                    )
                    Kind.CATEGORY -> {
                        val r = parseRoute("$mainUrl/categories/$catSlug/")
                        val saved = cachedLast(value) ?: "$mainUrl/categories/$catSlug/"
                        val sr = parseRoute(saved)
                        // Switch category, preserve sort of the current category page if known.
                        val s = sr.sortSlug ?: route.sortSlug
                        "$mainUrl/categories/$catSlug/" + (s?.let { "$it/" } ?: "")
                    }
                    else -> build(null, route.sortSlug, null)
                }
            }
            "Sort" -> build(route.categorySlug, sort, null)
            "Page" -> {
                val n = value.filter { it.isDigit() }.toIntOrNull() ?: 1
                build(route.categorySlug, route.sortSlug, n)
            }
            else -> entityUrl
        }
    }

    // ------------------------------------------------------------------ load

    override suspend fun load(url: String): LoadResponse? {
        val clean = url.substringBefore("#").substringBefore("?")
        return try {
            when (parseRoute(clean).kind) {
                Kind.VIDEO -> loadVideo(clean)
                Kind.MODEL, Kind.SITE, Kind.NETWORK, Kind.CATEGORY -> loadListing(clean)
                Kind.MODELS_DIR -> loadModelsDir(clean)
                Kind.SITES_DIR -> loadSitesDir(clean)
                Kind.CATEGORIES_DIR -> loadCategoriesDir(clean)
                Kind.OTHER -> loadListing(clean)
            }
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun loadVideo(url: String): LoadResponse? {
        lastListing = null // plain tags on a video page are global, not listing-scoped
        val doc = getDoc(url) ?: return null
        if (isNotFound(doc)) return null

        val rawTitle = doc.selectFirst("h1")?.text()?.replace(Regex("\\s+"), " ")?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null
        val dateMatch = Regex("""\s*/\s*\d{2}\.\d{2}\.(\d{4})\s*$""").find(rawTitle)
        val year = dateMatch?.groupValues?.get(1)?.toIntOrNull()
        val title = rawTitle.substringBeforeLast(" / ").trim().ifBlank { rawTitle }

        val poster = doc.selectFirst("video")?.attr("poster")?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.ifBlank { null }
        val fixedPoster = poster?.let { fixUrl(it) }

        val info = doc.selectFirst(".block-details .info") ?: doc
        fun infoLinks(cls: String, section: String): List<Pair<String, String>> {
            var links = info.select("a.$cls")
            if (links.isEmpty()) links = info.select("a[href*=/ $section/]".replace(" ", ""))
            return links.mapNotNull { a ->
                val href = fixUrl(a.attr("href").trim())
                val label = a.text().trim()
                if (href.isBlank() || label.isBlank()) null else label to href
            }.distinctBy { it.second }
        }
        val channels = infoLinks("btn_sponsor", "sites")
        val networks = infoLinks("btn_sponsor_group", "networks")
        val categories = infoLinks("btn_tag", "categories")
        val models = infoLinks("btn_model", "models")

        val description = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }

        val plot = buildString {
            channels.firstOrNull()?.let { append("Channel: ").append(it.first).append('\n') }
            networks.firstOrNull()?.let { append("Network: ").append(it.first).append('\n') }
            if (categories.isNotEmpty()) append("Categories: ").append(categories.joinToString(", ") { it.first }).append('\n')
            if (models.isNotEmpty()) append("Pornstars: ").append(models.joinToString(", ") { it.first }).append('\n')
            if (!description.isNullOrBlank()) {
                if (isNotEmpty()) append('\n')
                append(description)
            }
        }.trim()

        // Single plain-name tag set (no plain+prefixed duplicates): categories,
        // network name, channel name, model names. search() resolves plain names.
        val tags = buildList {
            addAll(categories.map { it.first })
            networks.firstOrNull()?.let { add(it.first) }
            channels.firstOrNull()?.let { add(it.first) }
            addAll(models.map { it.first })
        }.filter { it.isNotBlank() }.distinct()

        val recommendations = mutableListOf<SearchResponse>()
        models.forEach { (label, href) ->
            cacheEntity(label, href)
            recommendations.add(newMovieSearchResponse(label, href, TvType.NSFW) {})
        }
        channels.forEach { (label, href) ->
            cacheEntity(label, href)
            recommendations.add(newMovieSearchResponse(label, href, TvType.NSFW) {})
        }
        networks.forEach { (label, href) ->
            cacheEntity(label, href)
            recommendations.add(newMovieSearchResponse(label, href, TvType.NSFW) {})
        }
        categories.forEach { (label, href) ->
            cacheEntity(label, href)
            recommendations.add(newMovieSearchResponse(label, href, TvType.NSFW) {})
        }
        doc.videoCards().filter { it.url != url }.distinctBy { it.url }.forEach { recommendations.add(it) }

        val actors = models.map { Actor(it.first) }

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = fixedPoster
            this.backgroundPosterUrl = fixedPoster
            this.plot = plot.ifBlank { null }
            this.year = year
            this.tags = tags
            this.recommendations = recommendations
            if (actors.isNotEmpty()) addActors(actors)
        }
    }

    /**
     * Model / site(channel) / network / category listing page.
     * Hybrid presentation: TvSeries episodes = every video of the listing (all pages walked,
     * capped), AND the same videos duplicated in the recommendations grid (+ chips/sorts).
     */
    private suspend fun loadListing(url: String): LoadResponse? {
        val route = parseRoute(url)
        val doc = getDoc(url) ?: return null
        if (isNotFound(doc)) return null

        val blockTitle = doc.selectFirst(".block-model__title")?.text()?.trim()?.takeIf { it.isNotBlank() }
        val h1 = doc.selectFirst("h1")?.text()?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotBlank() }
        val title = when (route.kind) {
            Kind.CATEGORY -> h1?.substringBefore(" Porn Movies")?.trim()?.takeIf { it.isNotBlank() } ?: blockTitle
            Kind.MODEL -> blockTitle ?: h1?.substringBefore("'s Videos")?.trim()?.takeIf { it.isNotBlank() } ?: h1
            Kind.SITE -> blockTitle ?: h1?.removePrefix("Videos from ")?.trim()?.takeIf { it.isNotBlank() } ?: h1
            Kind.NETWORK -> blockTitle ?: h1?.removePrefix("Popular from ")?.trim()?.takeIf { it.isNotBlank() } ?: h1
            else -> blockTitle ?: h1
        } ?: return null

        val videos = doc.videoCards()
        val poster = absImg(doc.selectFirst(".block-model .img img"))
            ?: videos.firstOrNull()?.posterUrl
        val views = doc.selectFirst(".block-model__info .views")?.text()?.trim()?.takeIf { it.isNotBlank() }
        val country = if (route.kind == Kind.MODEL) {
            doc.selectFirst("a.country")?.attr("title")?.trim()?.takeIf { it.isNotBlank() }
        } else null
        val description = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.ifBlank { null }

        val plot = buildString {
            views?.let { append("Views: ").append(it).append('\n') }
            country?.let { append("Country: ").append(it).append('\n') }
            if (!description.isNullOrBlank()) {
                if (isNotEmpty()) append('\n')
                append(description)
            }
        }.trim()

        // Walk every page of this listing (SexTB actress-profile style) so "every video"
        // shows, not just page 1. Base = current URL minus a trailing page segment
        // (segment-count aware: numeric category slugs like /categories/50/ are not pages).
        val allVideos = LinkedHashMap<String, SearchResponse>()
        videos.forEach { allVideos.putIfAbsent(it.url, it) }
        if (hasNextPage(doc)) {
            val cleanUrl = url.ensureTrailingSlash()
            val segs = segmentsOf(cleanUrl)
            val hasPageSeg = segs.size > 2 && segs.last().all { it.isDigit() }
            val base = if (hasPageSeg) cleanUrl.substringBeforeLast("/${segs.last()}/") + "/" else cleanUrl
            for (p in 1..MAX_LISTING_PAGES) {
                val pageUrl = if (p == 1) base else "$base$p/"
                val pageDoc = if (pageUrl == url) doc else getDoc(pageUrl) ?: break
                var added = 0
                pageDoc.videoCards().forEach { card ->
                    if (allVideos.putIfAbsent(card.url, card) == null) added++
                }
                // Page 1 is pre-seeded above, so added==0 there is expected — never stop on p==1.
                if (added == 0 && p > 1) break
                if (!hasNextPage(pageDoc)) break
                delay(200)
            }
        }
        val episodes = allVideos.values.mapIndexed { index, item ->
            newEpisode(item.url) {
                this.name = item.name
                this.posterUrl = item.posterUrl
                this.episode = index + 1
            }
        }

        // Chips: exact scraped hrefs, synced with the web page.
        val chipCards = doc.select(".tags-related a.tags__item").mapNotNull { a ->
            val href = fixUrl(a.attr("href").trim()).takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val label = a.attr("title").trim().ifBlank { a.text().trim() }.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            cacheEntity(label, href)
            newMovieSearchResponse(label, href, TvType.NSFW) {}
        }.distinctBy { it.url to it.name }

        // Sorts: exact scraped hrefs.
        val sortCards = sortCardsOf(doc, url)

        // Recommendations order: chips + sorts first (web-style navigation on top),
        // then the videos grid, then Next Page.
        val recommendations = mutableListOf<SearchResponse>()
        recommendations.addAll(chipCards)
        sortCards.forEach { card ->
            if (recommendations.none { it.url == card.url && it.name == card.name }) recommendations.add(card)
        }
        recommendations.addAll(allVideos.values)
        nextPageCard(doc)?.let { recommendations.add(it) }

        // Short plain chip/sort labels as tags (flow several per row like the web).
        // Taps resolve contextually against this listing in search() (see LastListing),
        // and the plain text matches the chip card names in recommendations.
        val chipLabels = doc.select(".tags-related a.tags__item")
            .map { it.attr("title").trim().ifBlank { it.text().trim() } }
            .filter { it.isNotBlank() }
            .distinct()
        val currentSortLabel = doc.selectFirst(".sort strong")?.text()?.trim()?.takeIf { it.isNotBlank() }
        val sortLabels = (listOfNotNull(currentSortLabel) +
            doc.select(".sort ul a").map { it.text().trim() }.filter { it.isNotBlank() }).distinct()

        lastListing = LastListing(
            route.kind, route.slug,
            chipLabels.map { it.lowercase() }.toSet(),
            sortLabels.map { it.lowercase() }.toSet(),
            route.categorySlug, route.sortSlug
        )

        val tags = buildList {
            when (route.kind) {
                Kind.MODEL -> {
                    add(title)
                    addAll(chipLabels)
                    addAll(sortLabels)
                }
                Kind.SITE -> {
                    add(title)
                    addAll(chipLabels.filter { it != "All Network Videos" })
                    addAll(sortLabels)
                }
                Kind.NETWORK -> {
                    val clean = title.removeSuffix(" Network").trim().ifBlank { title }
                    add(clean)
                    addAll(chipLabels.filter { it != "All Network Videos" })
                    addAll(sortLabels)
                }
                Kind.CATEGORY -> {
                    add(title)
                    addAll(chipLabels)
                    addAll(sortLabels)
                }
                else -> add(title)
            }
        }.filter { it.isNotBlank() }.distinct()

        cacheEntity(title, url)
        cacheLast(title, url)
        route.slug?.let { cacheLast(it, url) }

        return newTvSeriesLoadResponse(title, url, TvType.NSFW, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.plot = plot.ifBlank { null }
            this.tags = tags
            this.recommendations = recommendations
        }
    }

    private suspend fun loadModelsDir(url: String): LoadResponse? {
        lastListing = null
        val doc = getDoc(url) ?: return null
        if (isNotFound(doc)) return null
        val h1 = doc.selectFirst("h1")?.text()?.replace(Regex("\\s+"), " ")?.trim()
        val title = h1?.takeIf { it.isNotBlank() } ?: "Pornstars"
        val cards = doc.modelDirCards()
        val recommendations = (cards + sortCardsOf(doc, url, "#_sort_list a") + listOfNotNull(nextPageCard(doc)))
            .distinctBy { it.url to it.name }
        val description = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.ifBlank { null }
        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = cards.firstOrNull()?.posterUrl
            this.plot = description
            this.recommendations = recommendations
        }
    }

    private suspend fun loadSitesDir(url: String): LoadResponse? {
        lastListing = null
        val doc = getDoc(url) ?: return null
        if (isNotFound(doc)) return null
        val h1 = doc.selectFirst("h1")?.text()?.replace(Regex("\\s+"), " ")?.trim()
        val title = h1?.takeIf { it.isNotBlank() } ?: "Sites"
        val cards = doc.siteDirCards()
        val recommendations = (cards + sortCardsOf(doc, url, "#list_content_sources_sponsors_list_sort_list a") + listOfNotNull(nextPageCard(doc)))
            .distinctBy { it.url to it.name }
        val description = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.ifBlank { null }
        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = cards.firstOrNull()?.posterUrl
            this.plot = description
            this.recommendations = recommendations
        }
    }

    private suspend fun loadCategoriesDir(url: String): LoadResponse? {
        lastListing = null
        val doc = getDoc(url) ?: return null
        if (isNotFound(doc)) return null
        val cards = doc.categoryDirCards()
        val description = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.ifBlank { null }
        return newMovieLoadResponse("Categories", url, TvType.NSFW, url) {
            this.posterUrl = cards.firstOrNull()?.posterUrl
            this.plot = description
            this.recommendations = cards
        }
    }

    // ------------------------------------------------------------------ links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = getDoc(data, data) ?: return false
        var found = false
        val seen = HashSet<String>()
        suspend fun emit(rawUrl: String, label: String) {
            val resolved = fixUrl(rawUrl.trim()).takeIf { it.startsWith("http") } ?: return
            if (!seen.add(resolved)) return
            val quality = Regex("(\\d{3,4})\\s*p", RegexOption.IGNORE_CASE)
                .find(label)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("(\\d{3,4})").find(label)?.groupValues?.get(1)?.toIntOrNull()
                ?: Qualities.Unknown.value
            callback.invoke(
                newExtractorLink(
                    name,
                    if (label.isBlank()) name else "$name ${label.trim()}",
                    resolved,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = data
                    this.quality = quality
                    this.headers = mapOf("User-Agent" to userAgent, "Referer" to data)
                }
            )
            found = true
        }
        doc.select("video source, source[src], source[data-src]").forEach { source ->
            val src = source.attr("src").trim().ifBlank { source.attr("data-src").trim() }
            if (src.isBlank() || src.startsWith("data:")) return@forEach
            emit(src, source.attr("label").ifBlank { source.attr("title") })
        }
        if (!found) {
            Regex("""https?://[^\s"'\\]+?\.mp4(?:\?[^\s"'\\]*)?""")
                .findAll(doc.html())
                .map { it.value }
                .filter { it.contains("get_file") }
                .forEach { emit(it, "") }
        }
        return found
    }

    // ------------------------------------------------------------------ parsing

    private fun Document.videoCards(): List<SearchResponse> {
        return select(".list-videos .item").mapNotNull { it.toVideoCard() }.distinctBy { it.url }
    }

    private fun Element.toVideoCard(): SearchResponse? {
        val anchor = selectFirst("a.thumb_img") ?: selectFirst("a[href*=/videos/]") ?: return null
        val href = anchor.attr("href").trim().takeIf { it.isNotBlank() } ?: return null
        val fixedUrl = fixUrl(href)
        if (!fixedUrl.contains("/videos/")) return null
        val title = anchor.attr("title").trim().takeIf { it.isNotBlank() }
            ?: selectFirst("a.thumb_title")?.text()?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotBlank() }
            ?: selectFirst("strong.title")?.text()?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotBlank() }
            ?: selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val poster = absImg(selectFirst("img"))
        val quality = if (selectFirst(".k4") != null) SearchQuality.HD else null
        return newMovieSearchResponse(title, fixedUrl, TvType.NSFW) {
            this.posterUrl = poster
            if (quality != null) this.quality = quality
        }
    }

    private fun Document.modelDirCards(): List<SearchResponse> {
        return select(".list-models a.item").mapNotNull { a ->
            val href = fixUrl(a.attr("href").trim()).takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val seg = segmentsOf(href)
            if (seg.size != 2 || seg[0] != "models") return@mapNotNull null
            if (seg[1] in MODEL_DIR_SORTS || seg[1].all { it.isDigit() }) return@mapNotNull null
            val label = a.attr("title").trim().takeIf { it.isNotBlank() }
                ?: a.selectFirst("strong.title")?.text()?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            cacheEntity(label, href)
            val poster = absImg(a.selectFirst("img"))
            newMovieSearchResponse(label, href, TvType.NSFW) { this.posterUrl = poster }
        }.distinctBy { it.url }
    }

    private fun Document.siteDirCards(): List<SearchResponse> {
        val container = selectFirst("#list_content_sources_sponsors_list_items") ?: return emptyList()
        return container.select("div.headline").mapNotNull { headline ->
            val label = headline.selectFirst("h2")?.text()?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val more = headline.selectFirst("a.more") ?: return@mapNotNull null
            val href = fixUrl(more.attr("href").trim()).takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val seg = segmentsOf(href)
            if (seg.size != 2 || seg[0] != "sites") return@mapNotNull null
            if (seg[1] in SITE_DIR_SORTS || seg[1].all { it.isDigit() }) return@mapNotNull null
            var poster: String? = null
            var sib = headline.nextElementSibling()
            var hops = 0
            while (sib != null && hops < 3) {
                poster = absImg(sib.selectFirst(".list-videos .item img"))
                if (poster != null) break
                sib = sib.nextElementSibling()
                hops++
            }
            cacheEntity(label, href)
            newMovieSearchResponse(label, href, TvType.NSFW) { this.posterUrl = poster }
        }.distinctBy { it.url }
    }

    private fun Document.categoryDirCards(): List<SearchResponse> {
        return select(".list-categories a.item").mapNotNull { a ->
            val href = fixUrl(a.attr("href").trim()).takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val seg = segmentsOf(href)
            if (seg.size != 2 || seg[0] != "categories") return@mapNotNull null
            val label = a.attr("title").trim().takeIf { it.isNotBlank() }
                ?: a.text().replace(Regex("\\s+"), " ").trim().takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            cacheEntity(label, href)
            newMovieSearchResponse(label, href, TvType.NSFW) {}
        }.distinctBy { it.url }
    }

    private fun sortCardsOf(doc: Document, currentUrl: String, selector: String = ".sort.sort-model ul a, .headline .sort ul a"): List<SearchResponse> {
        var links = doc.select(selector)
        if (links.isEmpty()) links = doc.select(".sort ul a")
        val cards = links.mapNotNull { a ->
            val label = a.text().trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val href = fixUrl(a.attr("href").trim()).takeIf { it.isNotBlank() } ?: return@mapNotNull null
            newMovieSearchResponse("Sort: $label", href, TvType.NSFW) {}
        }.distinctBy { it.url to it.name }.toMutableList()
        val currentLabel = doc.selectFirst(".sort strong")?.text()?.trim()?.takeIf { it.isNotBlank() }
        if (currentLabel != null && cards.none { it.name == "Sort: $currentLabel" }) {
            cards.add(0, newMovieSearchResponse("Sort: $currentLabel", fixUrl(currentUrl), TvType.NSFW) {})
        }
        return cards
    }

    private fun nextPageCard(doc: Document): SearchResponse? {
        val href = doc.selectFirst(".pagination li.next a")?.attr("href")?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return newMovieSearchResponse("Next Page", fixUrl(href), TvType.NSFW) {}
    }

    // ------------------------------------------------------------------ helpers

    private fun isNotFound(doc: Document): Boolean {
        if (doc.title().contains("Oops", ignoreCase = true)) return true
        val h1 = doc.selectFirst("h1")?.text()?.trim()
        val hasList = doc.selectFirst(".list-videos .item, .list-models a.item, .list-categories a.item, .block-model, .block-details") != null
        return h1.isNullOrEmpty() && !hasList
    }

    private fun hasNextPage(doc: Document): Boolean =
        doc.selectFirst(".pagination li.next a") != null

    private fun absImg(img: Element?): String? {
        if (img == null) return null
        val raw = listOf(img.attr("data-original"), img.attr("data-src"), img.attr("src"))
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("data:") }
            ?: return null
        return fixUrl(raw).takeIf { it.startsWith("http") }
    }

    private fun pageUrl(url: String, page: Int): String {
        if (page <= 1) return url
        return url.ensureTrailingSlash() + "$page/"
    }

    private fun String.ensureTrailingSlash(): String = if (endsWith("/")) this else "$this/"

    private fun slugify(value: String): String =
        value.lowercase().trim().replace(Regex("[^a-z0-9]+"), "-").trim('-')

    private fun titleCaseSlug(slug: String): String =
        slug.split("-").joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }

    private fun sortSlugForLabel(label: String): String = when (label.trim().lowercase()) {
        "latest", "last updated", "newest" -> "latest-updates"
        "top rated" -> "top-rated"
        "most viewed", "popular", "most popular" -> "most-popular"
        "most relevant", "relevance" -> "most-relevant"
        else -> label.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
    }

    private fun labelForSortSlug(slug: String): String = when (slug) {
        "latest-updates" -> "Latest"
        "top-rated" -> "Top Rated"
        "most-popular" -> "Most Viewed"
        "most-relevant" -> "Most Relevant"
        else -> titleCaseSlug(slug)
    }

    // ------------------------------------------------------------------ caches

    private val cacheLock = Any()

    private fun cacheEntity(name: String, url: String) {
        val key = name.trim().lowercase()
        if (key.isBlank() || url.isBlank()) return
        synchronized(cacheLock) { entityCache[key] = url }
    }

    private fun cachedEntity(name: String): String? {
        val key = name.trim().lowercase()
        return synchronized(cacheLock) { entityCache[key] }
    }

    private fun cacheLast(name: String, url: String) {
        val key = name.trim().lowercase()
        if (key.isBlank()) return
        synchronized(cacheLock) { lastUrlCache[key] = url }
    }

    private fun cachedLast(name: String): String? {
        val key = name.trim().lowercase()
        return synchronized(cacheLock) { lastUrlCache[key] }
    }

    companion object {
        /** Upper bound on listing pages walked for episodes, so huge networks cannot loop. */
        private const val MAX_LISTING_PAGES = 40

        private val SORT_SLUGS = setOf("latest-updates", "top-rated", "most-popular", "most-relevant")
        private val MODEL_DIR_SORTS = setOf("top-rated", "title", "total-videos")
        private val SITE_DIR_SORTS = setOf("title-az", "title-za", "top-rated", "total-videos")

        private val entityCache = mutableMapOf<String, String>()
        private val lastUrlCache = mutableMapOf<String, String>()
        private val probeMisses = mutableSetOf<String>()

        @Volatile
        private var categoryIndex: Map<String, String>? = null

        private val SORT_LABELS = setOf(
            "latest", "most viewed", "top rated", "most relevant",
            "last updated", "newest", "popular", "most popular", "relevance"
        )

        /** Most recently loaded listing, used to scope short plain chip/sort tag taps. */
        @Volatile
        private var lastListing: LastListing? = null

        private data class LastListing(
            val kind: Kind,
            val slug: String?,
            val chipLabels: Set<String>,
            val sortLabels: Set<String>,
            val categorySlug: String?,
            val sortSlug: String?
        )
    }
}
