package com.kraptor

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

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

    override val mainPage = mainPageOf(
        "$mainUrl/latest-updates/" to "Latest",
        "$mainUrl/top-rated/" to "Top Rated",
        "$mainUrl/most-popular/" to "Most Viewed"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = request.data.ensureTrailingSlash()
        val url = if (page <= 1) base else "$base$page/"
        val document = app.get(url, referer = mainUrl, headers = mapOf("User-Agent" to userAgent)).document
        val items = document.select("div.list-videos div.item, div.list-videos .item").toSearchResponses()
        return newHomePageResponse(
            HomePageList(request.name, items, true),
            items.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val url = "$mainUrl/search/$encoded/relevance/"
        val document = app.get(url, referer = mainUrl, headers = mapOf("User-Agent" to userAgent)).document
        return document.select("div.list-videos div.item, div.list-videos .item").toSearchResponses()
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url, referer = mainUrl, headers = mapOf("User-Agent" to userAgent)).document

        val rawTitle = document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null
        val title = rawTitle
            .substringBeforeLast(" / ").trim()
            .ifBlank { rawTitle }

        val poster = document.selectFirst("video")?.attr("poster")?.trim()?.ifBlank { null }
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.ifBlank { null }
        val fixedPoster = poster?.let { fixUrl(it) }

        val plot = document.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.ifBlank { null }

        val tags = document.select("a[href*=/tags/]").map { it.text().trim() }.filter { it.isNotBlank() }.distinct()

        val recommendations = document.select("div.list-videos div.item, div.list-videos .item").toSearchResponses()

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = fixedPoster
            this.plot = plot
            this.tags = tags
            this.recommendations = recommendations
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data, referer = mainUrl, headers = mapOf("User-Agent" to userAgent)).document
        return extractLinks(document, callback)
    }

    private suspend fun extractLinks(document: Document, callback: (ExtractorLink) -> Unit): Boolean {
        var found = false
        document.select("video source, source[src], source[data-src]").forEach { source ->
            val src = source.attr("src").trim().ifBlank { source.attr("data-src").trim() }
            if (src.isBlank()) return@forEach
            val resolved = fixUrl(src)
            if (!resolved.startsWith("http")) return@forEach
            val label = source.attr("label").ifBlank { source.attr("title") }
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
                    this.referer = "$mainUrl/"
                    this.quality = quality
                    this.headers = mapOf("User-Agent" to userAgent, "Referer" to "$mainUrl/")
                }
            )
            found = true
        }
        return found
    }

    private fun List<Element>.toSearchResponses(): List<SearchResponse> {
        val seen = HashSet<String>()
        return this.mapNotNull { it.toSearchResponse() }.filter { seen.add(it.url) }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val anchor = selectFirst("a.thumb_img") ?: selectFirst("a.thumb_title") ?: selectFirst("a[href*=/videos/]") ?: return null
        val href = anchor.attr("href").trim().ifBlank { return null }
        val fixedUrl = fixUrl(href)

        val title = (anchor.attr("title").trim().ifBlank { null })
            ?: selectFirst("a.thumb_title")?.text()?.trim()?.ifBlank { null }
            ?: selectFirst("strong.title")?.text()?.trim()?.ifBlank { null }
            ?: anchor.attr("alt").trim().ifBlank { null }
            ?: return null

        val img = selectFirst("img.thumb, img")
        val poster = img?.attr("data-src")?.trim()?.ifBlank { null }
            ?: img?.attr("src")?.trim()?.ifBlank { null }
        val fixedPoster = poster?.let { fixUrl(it) }?.takeUnless { it.startsWith("data:") }

        return newMovieSearchResponse(title, fixedUrl, TvType.NSFW) {
            this.posterUrl = fixedPoster
        }
    }

    private fun String.ensureTrailingSlash(): String = if (endsWith("/")) this else "$this/"
}
