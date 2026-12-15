package com.kraptor.googlephotos

import android.net.Uri
import com.lagradost.api.Log
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.VPNStatus
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class GooglePhotos : MainAPI() {
    override var mainUrl = GPApi.BASE
    override var name = "Google Photos"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Others)
    override val vpnStatus = VPNStatus.MightBeNeeded

    override val mainPage = mainPageOf(
        "albums" to "📁 Albums",
        "videos" to "🎬 Videos",
    )

    // ------------------------------------------------------------------ constants & refs

    private companion object {
        const val TAG = "GooglePhotos"
        const val LOGIN_URL = "${GPApi.BASE}/gp/login"
        const val LOGIN_ICON = "https://www.google.com/s2/favicons?sz=256&domain=photos.google.com"
        const val SESSION_TTL_MS = 20 * 60 * 1000L
        const val MAX_ALBUM_PAGES = 40
        const val MAX_LISTING_PAGES = 40
    }

    private data class AlbumRef(
        val key: String,
        val auth: String?,
        val title: String,
        val thumb: String?,
        val shared: Boolean,
    )

    private data class VideoRef(
        val key: String,
        val album: String?,
        val auth: String?,
        val durationMs: Long?,
        val thumb: String?,
        val timestampMs: Long?,
        val albumTitle: String?,
    )

    private data class CachedSession(
        val cookie: String,
        val accountIndex: Int,
        val session: GPApi.Session,
        val createdAt: Long,
    )

    private data class Candidate(
        val displayName: String,
        val quality: Int,
        val url: String,
    )

    // ------------------------------------------------------------------ state

    private val sessionMutex = Mutex()

    @Volatile
    private var cachedSession: CachedSession? = null

    private val albumTokens = ConcurrentHashMap<Int, String>()
    private val videoTokens = ConcurrentHashMap<Int, Pair<String, Long?>>()
    private val searchTokens = ConcurrentHashMap<String, String>()
    @Volatile
    private var tokensCookie: String? = null

    // ------------------------------------------------------------------ session helpers

    private fun currentCookie(): String =
        try {
            GPAuth.cookie()
        } catch (e: Exception) {
            Log.d(TAG, "cookie read failed: ${e.message}")
            ""
        }

    private fun currentUserAgent(): String =
        try {
            GPAuth.userAgent()
        } catch (e: Exception) {
            GPApi.DEFAULT_UA
        }

    private suspend fun session(): Pair<String, GPApi.Session>? {
        val cookie = currentCookie()
        if (cookie.isBlank()) return null
        val ua = currentUserAgent()
        val account = try {
            GPAuth.accountIndex()
        } catch (e: Exception) {
            0
        }
        val now = System.currentTimeMillis()
        val cached = cachedSession
        if (cached != null && cached.cookie == cookie && cached.accountIndex == account &&
            now - cached.createdAt < SESSION_TTL_MS
        ) {
            return cookie to cached.session
        }
        return sessionMutex.withLock {
            val again = cachedSession
            val current = System.currentTimeMillis()
            if (again != null && again.cookie == cookie && again.accountIndex == account &&
                current - again.createdAt < SESSION_TTL_MS
            ) {
                return@withLock cookie to again.session
            }
            var bootstrapped = try {
                GPApi.bootstrap(cookie, account, ua)
            } catch (e: Exception) {
                Log.d(TAG, "bootstrap error: ${e.message}")
                null
            }
            if (bootstrapped == null) {
                bootstrapped = try {
                    // Wrong /u/N slot is the usual cause of "cookies saved but
                    // validation failed"; try every slot and adopt the working one.
                    GPApi.bootstrapAny(cookie, account, ua)
                } catch (e: Exception) {
                    null
                }
            }
            if (bootstrapped == null) {
                cachedSession = null
                Log.d(TAG, "session unavailable (not signed in or cookies expired)")
                return@withLock null
            }
            if (bootstrapped.accountIndex != account) {
                try {
                    GPAuth.setAccountIndex(bootstrapped.accountIndex)
                } catch (e: Exception) {
                    Log.d(TAG, "failed to persist account index: ${e.message}")
                }
            }
            cachedSession = CachedSession(cookie, bootstrapped.accountIndex, bootstrapped, current)
            cookie to bootstrapped
        }
    }

    private fun ensureTokensForCurrentCookie() {
        val cookie = currentCookie()
        val account = try {
            GPAuth.accountIndex()
        } catch (e: Exception) {
            0
        }
        val key = "$account|$cookie"
        if (key != tokensCookie) {
            tokensCookie = key
            albumTokens.clear()
            videoTokens.clear()
            searchTokens.clear()
        }
    }

    // ------------------------------------------------------------------ URL builders & parsers

    private fun albumUrl(album: GPApi.Album): String {
        val query = buildString {
            append("auth=").append(Uri.encode(album.authKey.orEmpty()))
            append("&title=").append(Uri.encode(album.title))
            append("&thumb=").append(Uri.encode(album.thumb.orEmpty()))
            album.count?.let { append("&count=").append(it) }
            if (album.isShared) append("&shared=1")
        }
        return "${GPApi.BASE}/gp/album/${Uri.encode(album.key)}?$query"
    }

    private fun videoUrl(
        item: GPApi.MediaItem,
        albumKey: String? = null,
        authKey: String? = null,
        albumTitle: String? = null,
    ): String {
        val query = buildString {
            append("album=").append(Uri.encode(albumKey.orEmpty()))
            append("&auth=").append(Uri.encode(authKey.orEmpty()))
            append("&d=").append((item.durationMs ?: 0L).toString())
            append("&ts=").append((item.timestampMs ?: 0L).toString())
            append("&thumb=").append(Uri.encode(item.thumb.orEmpty()))
            if (!albumTitle.isNullOrBlank()) append("&title=").append(Uri.encode(albumTitle))
        }
        return "${GPApi.BASE}/gp/video/${Uri.encode(item.key)}?$query"
    }

    private fun isLoginUrl(url: String): Boolean = url.contains("/gp/login")
    private fun isAlbumUrl(url: String): Boolean = url.contains("/gp/album/")
    private fun isVideoUrl(url: String): Boolean = url.contains("/gp/video/")

    private fun parseAlbumUrl(url: String): AlbumRef? {
        val uri = try {
            Uri.parse(url)
        } catch (e: Exception) {
            return null
        }
        val segments = uri.pathSegments ?: return null
        val idx = segments.indexOf("album")
        if (idx < 0 || idx + 1 >= segments.size) return null
        val key = segments[idx + 1].takeIf { it.isNotBlank() } ?: return null
        return AlbumRef(
            key = key,
            auth = uri.getQueryParameter("auth")?.takeIf { it.isNotBlank() },
            title = uri.getQueryParameter("title").orEmpty(),
            thumb = uri.getQueryParameter("thumb")?.takeIf { it.isNotBlank() },
            shared = uri.getQueryParameter("shared") == "1",
        )
    }

    private fun parseVideoUrl(url: String): VideoRef? {
        val uri = try {
            Uri.parse(url)
        } catch (e: Exception) {
            return null
        }
        val segments = uri.pathSegments ?: return null
        val idx = segments.indexOf("video")
        if (idx < 0 || idx + 1 >= segments.size) return null
        val key = segments[idx + 1].takeIf { it.isNotBlank() } ?: return null
        return VideoRef(
            key = key,
            album = uri.getQueryParameter("album")?.takeIf { it.isNotBlank() },
            auth = uri.getQueryParameter("auth")?.takeIf { it.isNotBlank() },
            durationMs = uri.getQueryParameter("d")?.toLongOrNull()?.takeIf { it > 0L },
            thumb = uri.getQueryParameter("thumb")?.takeIf { it.isNotBlank() },
            timestampMs = uri.getQueryParameter("ts")?.toLongOrNull()?.takeIf { it > 0L },
            albumTitle = uri.getQueryParameter("title")?.takeIf { it.isNotBlank() },
        )
    }

    // ------------------------------------------------------------------ formatting helpers

    private fun formatDate(ms: Long?): String? {
        if (ms == null || ms <= 0L) return null
        return try {
            SimpleDateFormat("d MMM yyyy", Locale.US).format(Date(ms))
        } catch (e: Exception) {
            null
        }
    }

    private fun formatDuration(ms: Long?): String? {
        val totalSeconds = (ms ?: 0L) / 1000L
        if (totalSeconds <= 0L) return null
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    private fun minutesOf(ms: Long?): Int? {
        if (ms == null || ms <= 0L) return null
        val minutes = ((ms + 59_999L) / 60_000L).toInt()
        return minutes.coerceAtLeast(1)
    }

    private fun videoTitle(item: GPApi.MediaItem, prefix: String = "Video"): String {
        val date = formatDate(item.timestampMs)
        val duration = formatDuration(item.durationMs)
        val parts = listOfNotNull(date, duration)
        return if (parts.isEmpty()) prefix else "$prefix · ${parts.joinToString(" · ")}"
    }

    // ------------------------------------------------------------------ login sentinel

    private fun loginSearchResponse(): SearchResponse =
        newMovieSearchResponse("🔐 Sign in to Google Photos", LOGIN_URL, TvType.Others) {
            posterUrl = LOGIN_ICON
        }

    private suspend fun loginLoadResponse(url: String): LoadResponse =
        newMovieLoadResponse("Sign in to Google Photos", url, TvType.Others, url) {
            posterUrl = LOGIN_ICON
            plot = "Google blocks Google sign-in inside apps (“This browser or app may not be secure”), so the " +
                "working method is cookie import: sign in to photos.google.com in a real browser (on a phone: " +
                "Kiwi Browser + Cookie-Editor), export the cookies, then tap this tile and choose “Paste cookies”. " +
                "After the cookies validate, this page shows your albums and videos."
            tags = listOf("Google Photos", "Login required", "Cookie import")
        }

    // ------------------------------------------------------------------ main page

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            when (request.data) {
                "albums" -> albumsPage(page, request.name)
                "videos" -> videosPage(page, request.name)
                else -> newHomePageResponse(request.name, emptyList(), false)
            }
        } catch (e: Exception) {
            Log.d(TAG, "getMainPage(${request.data}, page=$page) failed: ${e.message}")
            newHomePageResponse(request.name, emptyList(), false)
        }
    }

    private suspend fun albumsPage(page: Int, sectionName: String): HomePageResponse {
        ensureTokensForCurrentCookie()
        val activeSession = session()
            ?: return newHomePageResponse(sectionName, listOf(loginSearchResponse()), false)
        val (cookie, session) = activeSession
        val token: String? = if (page <= 1) {
            null
        } else {
            albumTokens[page] ?: return newHomePageResponse(sectionName, emptyList(), false)
        }
        val ua = currentUserAgent()
        val result = GPApi.albums(cookie, session, token, ua)
        if (result.next != null) albumTokens[page + 1] = result.next
        val headers = GPApi.headers(cookie, ua)
        val items: List<SearchResponse> = result.albums.map { album ->
            newTvSeriesSearchResponse(album.title.ifBlank { "Album" }, albumUrl(album), TvType.Others) {
                posterUrl = album.thumb
                posterHeaders = headers
            }
        }
        return newHomePageResponse(sectionName, items, result.next != null && page < MAX_LISTING_PAGES)
    }

    private suspend fun videosPage(page: Int, sectionName: String): HomePageResponse {
        ensureTokensForCurrentCookie()
        val activeSession = session()
            ?: return newHomePageResponse(sectionName, listOf(loginSearchResponse()), false)
        val (cookie, session) = activeSession
        val token: Pair<String?, Long?> = if (page <= 1) {
            Pair(null, null)
        } else {
            videoTokens[page] ?: return newHomePageResponse(sectionName, emptyList(), false)
        }
        val ua = currentUserAgent()
        val result = GPApi.timeline(cookie, session, token.first, token.second, ua, pageSize = 500)
        if (result.next != null) {
            videoTokens[page + 1] = Pair(result.next, result.lastTimestamp)
        }
        val headers = GPApi.headers(cookie, ua)
        val items: List<SearchResponse> = result.items
            .filter { it.isVideo }
            .map { item ->
                newMovieSearchResponse(videoTitle(item), videoUrl(item), TvType.Others) {
                    posterUrl = item.thumb
                    posterHeaders = headers
                }
            }
        return newHomePageResponse(sectionName, items, result.next != null && page < MAX_LISTING_PAGES)
    }

    // ------------------------------------------------------------------ search

    override suspend fun search(query: String, page: Int): SearchResponseList {
        return try {
            val q = query.trim()
            if (q.isEmpty()) return newSearchResponseList(emptyList(), false)
            ensureTokensForCurrentCookie()
            val activeSession = session() ?: return newSearchResponseList(emptyList(), false)
            val (cookie, session) = activeSession
            val tokenKey = "$q|$page"
            val token: String? = if (page <= 1) {
                null
            } else {
                searchTokens[tokenKey] ?: return newSearchResponseList(emptyList(), false)
            }
            val ua = currentUserAgent()
            val result = GPApi.search(cookie, session, q, token, ua)
            if (result.next != null) searchTokens["$q|${page + 1}"] = result.next
            val headers = GPApi.headers(cookie, ua)
            val items: List<SearchResponse> = result.items
                .filter { it.isVideo }
                .map { item ->
                    newMovieSearchResponse(videoTitle(item), videoUrl(item), TvType.Others) {
                        posterUrl = item.thumb
                        posterHeaders = headers
                    }
                }
            newSearchResponseList(items, result.next != null && page < MAX_LISTING_PAGES)
        } catch (e: Exception) {
            Log.d(TAG, "search failed: ${e.message}")
            newSearchResponseList(emptyList(), false)
        }
    }

    // ------------------------------------------------------------------ load

    override suspend fun load(url: String): LoadResponse? {
        return try {
            when {
                isLoginUrl(url) -> {
                    // Tapping the "Sign in to Google Photos" tile opens the login
                    // dialog (with the Sign in with Google button) straight away.
                    GPAuth.requestSignInFromUi()
                    loginLoadResponse(url)
                }
                isAlbumUrl(url) -> loadAlbum(url)
                isVideoUrl(url) -> loadVideo(url)
                else -> null
            }
        } catch (e: Exception) {
            Log.d(TAG, "load failed: ${e.message}")
            null
        }
    }

    private suspend fun loadAlbum(url: String): LoadResponse? {
        val ref = parseAlbumUrl(url) ?: return null
        val activeSession = session() ?: return loginLoadResponse(url)
        val (cookie, session) = activeSession
        val ua = currentUserAgent()
        val headers = GPApi.headers(cookie, ua)

        val allItems = mutableListOf<GPApi.MediaItem>()
        var pageToken: String? = null
        var rpcTitle: String? = null
        var pages = 0
        val seenTokens = mutableSetOf<String>()
        do {
            val page = try {
                GPApi.albumPage(cookie, session, ref.key, ref.auth, pageToken, ua)
            } catch (e: Exception) {
                Log.d(TAG, "albumPage failed: ${e.message}")
                break
            }
            if (rpcTitle.isNullOrBlank() && !page.title.isNullOrBlank()) rpcTitle = page.title
            allItems.addAll(page.items)
            val next = page.next
            pageToken = if (next != null && seenTokens.add(next)) next else null
            pages++
        } while (pageToken != null && pages < MAX_ALBUM_PAGES)

        val videos = allItems.filter { it.isVideo }
        val albumTitle = rpcTitle?.takeIf { it.isNotBlank() }
            ?: ref.title.takeIf { it.isNotBlank() }
            ?: "Album"
        val cover = ref.thumb ?: allItems.firstOrNull()?.thumb

        val fileNames: Map<String, String> = if (videos.isNotEmpty()) {
            try {
                GPApi.fileNames(cookie, session, videos.map { it.key }, ua)
            } catch (e: Exception) {
                Log.d(TAG, "fileNames failed: ${e.message}")
                emptyMap()
            }
        } else {
            emptyMap()
        }

        val episodes = videos.mapIndexed { index, item ->
            val fileName = fileNames[item.key]?.takeIf { it.isNotBlank() }
            val runTime = minutesOf(item.durationMs)
            newEpisode(videoUrl(item, albumKey = ref.key, authKey = ref.auth, albumTitle = albumTitle)) {
                name = fileName ?: videoTitle(item, "Video ${index + 1}")
                episode = index + 1
                posterUrl = item.thumb
                if (runTime != null) this.runTime = runTime
            }
        }

        val itemCount = allItems.size
        val plot = if (videos.isEmpty()) {
            "This album has no videos (photos are hidden)."
        } else {
            val videoWord = if (videos.size == 1) "video" else "videos"
            val itemWord = if (itemCount == 1) "item" else "items"
            "${videos.size} $videoWord · $itemCount $itemWord in this album. Photos are hidden; only videos are shown."
        }
        val tags = mutableListOf("Google Photos")
        if (ref.shared) tags.add("Shared album")

        return newTvSeriesLoadResponse(albumTitle, url, TvType.Others, episodes) {
            posterUrl = cover
            posterHeaders = headers
            this.plot = plot
            this.tags = tags
        }
    }

    private suspend fun loadVideo(url: String): LoadResponse? {
        val ref = parseVideoUrl(url) ?: return null
        val activeSession = session() ?: return loginLoadResponse(url)
        val (cookie, session) = activeSession
        val ua = currentUserAgent()
        val headers = GPApi.headers(cookie, ua)

        var durationMs = ref.durationMs
        try {
            val info = GPApi.itemInfo(cookie, session, ref.key, ref.album, ref.auth, ua)
            if ((durationMs == null || durationMs <= 0L) && info?.durationMs != null) {
                durationMs = info.durationMs
            }
        } catch (e: Exception) {
            Log.d(TAG, "itemInfo failed: ${e.message}")
        }

        val titleParts = listOfNotNull("Video", formatDate(ref.timestampMs), formatDuration(durationMs))
        val title = titleParts.joinToString(" · ")
        val plot = if (!ref.albumTitle.isNullOrBlank()) {
            "Google Photos video from album “${ref.albumTitle}”."
        } else {
            "Google Photos video from your library."
        }

        return newMovieLoadResponse(title, url, TvType.Others, url) {
            posterUrl = ref.thumb
            posterHeaders = headers
            duration = minutesOf(durationMs)
            this.plot = plot
            tags = listOf("Google Photos")
        }
    }

    // ------------------------------------------------------------------ loadLinks

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        return try {
            if (isLoginUrl(data)) {
                // Pressing Play on the login tile is another chance to show the
                // sign-in dialog on hosts that do not open it from load().
                GPAuth.requestSignInFromUi()
                return false
            }
            if (!isVideoUrl(data)) return false
            val ref = parseVideoUrl(data) ?: return false
            val activeSession = session()
            if (activeSession == null) {
                Log.d(TAG, "loadLinks: not signed in")
                return false
            }
            val (cookie, session) = activeSession
            val ua = currentUserAgent()
            val requestHeaders = GPApi.headers(cookie, ua)

            var info: GPApi.ItemInfo? = null
            try {
                info = GPApi.itemInfo(cookie, session, ref.key, ref.album, ref.auth, ua)
            } catch (e: Exception) {
                Log.d(TAG, "loadLinks: itemInfo failed: ${e.message}")
            }

            val candidates = mutableListOf<Candidate>()
            fun addCandidate(name: String, quality: Int, url: String?) {
                val trimmed = url?.trim().orEmpty()
                if (trimmed.isNotEmpty()) candidates.add(Candidate(name, quality, trimmed))
            }
            // `=m18` 360p, `=m22` 720p, `=m37` 1080p, `=dv` full-HD transcode (Google Photos URL suffixes).
            addCandidate("Original", 2160, info?.downloadOriginalUrl)
            addCandidate("Stream (high)", 1080, GPApi.withSuffix(ref.thumb, "=dv"))
            addCandidate("Stream 1080p", 1080, GPApi.withSuffix(ref.thumb, "=m37"))
            addCandidate("Stream 720p", 720, GPApi.withSuffix(ref.thumb, "=m22"))
            addCandidate("Web", 720, info?.downloadUrl)
            addCandidate("Stream 360p", 360, GPApi.withSuffix(ref.thumb, "=m18"))

            val seenUrls = mutableSetOf<String>()
            var emitted = false

            // Probe candidates concurrently so a slow/dead URL does not serialize link loading.
            val unique = mutableListOf<Candidate>()
            for (candidate in candidates) {
                if (seenUrls.add(candidate.url)) unique.add(candidate)
            }
            val playable = coroutineScope {
                unique.map { candidate -> async { probePlayable(candidate.url, requestHeaders) } }.awaitAll()
            }
            for ((index, candidate) in unique.withIndex()) {
                if (!playable[index]) continue
                callback(
                    newExtractorLink(
                        source = candidate.displayName,
                        name = candidate.displayName,
                        url = candidate.url,
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        referer = "${GPApi.BASE}/"
                        quality = candidate.quality
                        headers = GPApi.headers(cookie, ua)
                    }
                )
                emitted = true
            }

            if (!emitted) {
                val fallback = try {
                    GPApi.downloadUrl(cookie, session, listOf(ref.key), ref.auth, ua)
                } catch (e: Exception) {
                    Log.d(TAG, "loadLinks: downloadUrl fallback failed: ${e.message}")
                    null
                }
                val fallbackUrl = fallback?.trim().orEmpty()
                if (fallbackUrl.isNotEmpty() && seenUrls.add(fallbackUrl) &&
                    probePlayable(fallbackUrl, requestHeaders)
                ) {
                    callback(
                        newExtractorLink(
                            source = "Download",
                            name = "Download",
                            url = fallbackUrl,
                            type = ExtractorLinkType.VIDEO,
                        ) {
                            referer = "${GPApi.BASE}/"
                            quality = 1080
                            headers = GPApi.headers(cookie, ua)
                        }
                    )
                    emitted = true
                }
            }

            if (!emitted) {
                Log.d(TAG, "loadLinks: no playable stream found for mediaKey=${ref.key.take(12)}…")
            }
            emitted
        } catch (e: Exception) {
            Log.d(TAG, "loadLinks failed: ${e.message}")
            false
        }
    }

    /** Strips query strings (download tokens) before a URL goes into logcat. */
    private fun logUrl(url: String): String {
        return try {
            val uri = java.net.URI(url)
            val host = uri.host ?: uri.authority.orEmpty()
            val path = uri.path.orEmpty().take(60)
            "$host$path"
        } catch (e: Exception) {
            url.substringBefore('?').take(80)
        }
    }

    /** Cheap GET probe (Range 0-1) to make sure the URL returns media and not an HTML login page. */
    private suspend fun probePlayable(url: String, headers: Map<String, String>): Boolean {
        var response: NiceResponse? = null
        return try {
            response = app.get(
                url = url,
                headers = headers + mapOf("Range" to "bytes=0-1"),
                timeout = 12L, // NiceHttp timeout is in seconds
            )
            val code = response.code
            if (code !in 200..299) {
                Log.d(TAG, "probe skip: http $code ${logUrl(url)}")
                false
            } else {
                val contentType = response.headers["Content-Type"]?.lowercase(Locale.US).orEmpty()
                if (contentType.contains("text/html") ||
                    contentType.contains("application/json") ||
                    contentType.contains("text/xml") ||
                    contentType.contains("text/plain") ||
                    contentType.contains("image/")
                ) {
                    Log.d(TAG, "probe skip: content-type=$contentType ${logUrl(url)}")
                    false
                } else {
                    true
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "probe failed: ${e.javaClass.simpleName} ${logUrl(url)}")
            false
        } finally {
            try {
                response?.body?.close()
            } catch (e: Exception) {
                // ignore
            }
        }
    }
}
