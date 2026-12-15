package com.kraptor.googlephotos

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.FormBody
import java.net.URLEncoder

/**
 * Google Photos web (photos.google.com) internal API client.
 *
 * This file is the single source of truth for the undocumented `batchexecute`
 * RPC protocol used by the Photos web UI. Keep the public signatures stable:
 * GooglePhotos.kt and GooglePhotosAuth.kt compile against them.
 *
 * Protocol reference: xob0t/google_photos_web_client (gpwc) + xob0t/Google-Photos-Toolkit.
 */
object GPApi {
    const val BASE = "https://photos.google.com"

    const val DEFAULT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val TAG = "GooglePhotos"
    private val mapper = ObjectMapper()
    private val nodes = JsonNodeFactory.instance
    private val accountIndexRegex = Regex("/u/([0-9]+)(?:[/?#]|$)")

    /** Tokens scraped from the photos.google.com bootstrap page (`window.WIZ_global_data`). */
    data class Session(
        val at: String,
        val fsid: String,
        val bl: String,
        val path: String,
        val email: String?,
        val accountIndex: Int,
    )

    data class Album(
        val key: String,
        val title: String,
        val authKey: String?,
        val thumb: String?,
        val count: Int?,
        val isShared: Boolean = false,
    )

    data class MediaItem(
        val key: String,
        val dedupKey: String? = null,
        val thumb: String? = null,
        val width: Int? = null,
        val height: Int? = null,
        /** Capture/upload time in milliseconds, normalized by the parser. */
        val timestampMs: Long? = null,
        /** Video duration in milliseconds; null for photos. Presence marks a video. */
        val durationMs: Long? = null,
        val isLivePhoto: Boolean = false,
    ) {
        // Live photos carry a motion clip but are still photos; only real videos are listed.
        val isVideo: Boolean get() = (durationMs ?: 0L) > 0L && !isLivePhoto
    }

    data class AlbumsPage(
        val albums: List<Album> = emptyList(),
        val next: String? = null,
    )

    data class AlbumPage(
        val items: List<MediaItem> = emptyList(),
        val next: String? = null,
        val title: String? = null,
    )

    data class TimelinePage(
        val items: List<MediaItem> = emptyList(),
        val next: String? = null,
        val lastTimestamp: Long? = null,
    )

    data class ItemInfo(
        val key: String? = null,
        val downloadUrl: String? = null,
        val downloadOriginalUrl: String? = null,
        val durationMs: Long? = null,
        val livePhotoVideoUrl: String? = null,
    )

    /** Splits a Cookie header into name/value pairs for NiceHttp's `cookies` parameter. */
    fun cookieMap(cookie: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        for (part in cookie.split(';')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            val name = trimmed.substring(0, eq).trim()
            val value = trimmed.substring(eq + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty()) result[name] = value
        }
        return result
    }

    // ------------------------------------------------------------------ bootstrap

    private fun htmlHeaders(userAgent: String): Map<String, String> = mapOf(
        "User-Agent" to userAgent,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
    )

    /** True when a final URL is Google's signed-out landing page instead of the Photos app. */
    private fun isSignedOutUrl(url: String): Boolean =
        url.contains("accounts.google.com") ||
            url.contains("ServiceLogin") ||
            url.contains("/photos/about")

    /** Loads the Photos HTML bootstrap. Returns null when the cookie session is not signed in. */
    suspend fun bootstrap(cookie: String, accountIndex: Int, userAgent: String): Session? {
        if (cookie.isBlank()) return null
        val basePath = basePath(accountIndex)
        val response = GPHttp.get(
            url = "$BASE$basePath",
            headers = htmlHeaders(userAgent),
            cookie = cookie,
            timeoutSeconds = 30L,
        ) ?: return null
        val finalUrl = response.url
        if (isSignedOutUrl(finalUrl)) {
            Log.d(TAG, "bootstrap: redirected to Google login (not signed in) $finalUrl")
            return null
        }
        // Google may serve a different slot than the one requested (for example
        // /u/1 -> /u/0 when that slot is empty). Trust the URL and adopt it.
        val effectiveIndex = accountIndexRegex.find(finalUrl)
            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        if (effectiveIndex != accountIndex) {
            Log.d(TAG, "bootstrap: account index $accountIndex resolved to $effectiveIndex")
        }
        return parseBootstrap(response.body, effectiveIndex)
    }

    /**
     * Tries the configured account index first, then the other Google account slots.
     *
     * Cookie exports often belong to a different `/u/N` slot than the one the user
     * guessed (or the slot redirects to another account), so the first slot that
     * returns a signed-in Photos page wins. The returned Session carries the real
     * account index, which callers should persist.
     */
    suspend fun bootstrapAny(cookie: String, preferredIndex: Int, userAgent: String): Session? {
        val order = listOf(preferredIndex.coerceAtLeast(0)) + (0..7)
        val tried = HashSet<Int>()
        for (index in order) {
            if (!tried.add(index)) continue
            val session = bootstrap(cookie, index, userAgent)
            if (session != null) {
                if (session.accountIndex != preferredIndex) {
                    Log.d(TAG, "bootstrapAny: using account index ${session.accountIndex}")
                }
                return session
            }
        }
        return null
    }

    /** One probe result used by the in-app session diagnostics. */
    data class BootstrapProbe(
        val index: Int,
        val httpCode: Int,
        val finalUrl: String,
        val redirectedToLogin: Boolean,
        val hasWizData: Boolean,
        val hasAtToken: Boolean,
        val hasInitData: Boolean,
        val hasBatchexecute: Boolean,
        val htmlLength: Int,
        val error: String? = null,
    )

    /** Checks every account slot and reports what Google returned (no cookie values). */
    suspend fun diagnose(cookie: String, userAgent: String, indexes: IntRange = 0..7): List<BootstrapProbe> {
        val probes = mutableListOf<BootstrapProbe>()
        for (index in indexes) {
            val response = GPHttp.get(
                url = "$BASE${basePath(index)}",
                headers = htmlHeaders(userAgent),
                cookie = cookie,
                timeoutSeconds = 20L,
            )
            probes += if (response == null) {
                BootstrapProbe(index, 0, "", false, false, false, false, false, 0, "request failed")
            } else {
                BootstrapProbe(
                    index = index,
                    httpCode = response.code,
                    finalUrl = response.url,
                    redirectedToLogin = isSignedOutUrl(response.url),
                    hasWizData = response.body.contains("WIZ_global_data"),
                    hasAtToken = response.body.contains("\"SNlM0e\""),
                    hasInitData = response.body.contains("AF_initDataCallback"),
                    hasBatchexecute = response.body.contains("Im6cmf") || response.body.contains("batchexecute"),
                    htmlLength = response.body.length,
                )
            }
        }
        return probes
    }

    /**
     * Proves that a Cookie header really leaves the device and is not stripped by the
     * HTTP stack. Uses a harmless probe cookie -- never the Google session cookies.
     */
    data class TransportProbe(val url: String, val cookieReached: Boolean, val error: String? = null)

    suspend fun transportProbe(userAgent: String): TransportProbe {
        val targets = listOf("https://postman-echo.com/headers", "https://httpbingo.org/headers")
        for (url in targets) {
            val response = GPHttp.get(
                url = url,
                headers = mapOf("User-Agent" to userAgent, "Accept" to "application/json"),
                cookie = "gp_transport_probe=1",
                timeoutSeconds = 20L,
            )
            if (response == null || response.code !in 200..299) {
                Log.d(TAG, "transport probe $url http ${response?.code}")
                continue
            }
            val headers = mapper.readTree(response.body).path("headers")
            var echoed = ""
            val fields = headers.fields()
            while (fields.hasNext()) {
                val entry = fields.next()
                if (entry.key.equals("cookie", ignoreCase = true)) {
                    echoed = entry.value.asText("")
                }
            }
            // httpbingo returns header values as arrays; accept both shapes.
            val value = if (echoed.isBlank() && headers.path("Cookie").isArray) {
                headers.path("Cookie").path(0).asText("")
            } else {
                echoed
            }
            return TransportProbe(url, value.contains("gp_transport_probe=1"))
        }
        return TransportProbe(targets.first(), false, "echo servers unreachable")
    }

    /** One HTTP stack's view of a signed-in `/albums` request. */
    data class StackProbe(
        val label: String,
        val code: Int,
        val finalUrl: String,
        val signedIn: Boolean,
        val error: String? = null,
    )

    /**
     * Requests `/albums` twice: once through this plugin's own OkHttp client and once
     * through the host app's shared client. A difference between the two pinpoints a
     * host-stack problem (for example a stripped Cookie header) instead of bad cookies.
     */
    suspend fun stackProbes(cookie: String, userAgent: String): List<StackProbe> {
        val url = "$BASE/albums"
        val own = GPHttp.get(url = url, headers = htmlHeaders(userAgent), cookie = cookie, timeoutSeconds = 25L)
        val ownProbe = if (own == null) {
            StackProbe("own client", 0, "", false, "request failed")
        } else {
            StackProbe(
                label = "own client",
                code = own.code,
                finalUrl = own.url,
                signedIn = !isSignedOutUrl(own.url) && own.body.contains("WIZ_global_data"),
            )
        }
        val hostProbe = try {
            val response = app.get(
                url = url,
                headers = htmlHeaders(userAgent),
                cookies = cookieMap(cookie),
                timeout = 25L,
            )
            StackProbe(
                label = "host app",
                code = response.code,
                finalUrl = response.url,
                signedIn = !isSignedOutUrl(response.url) &&
                    response.textLarge.contains("WIZ_global_data"),
            )
        } catch (e: Exception) {
            Log.d(TAG, "host stack probe failed: ${e.message}")
            StackProbe("host app", 0, "", false, e.message)
        }
        return listOf(ownProbe, hostProbe)
    }

    private fun parseBootstrap(html: String, accountIndex: Int): Session? {
        // The bootstrap JSON lives in a <script data-id="_gd"> tag as
        // `window.WIZ_global_data = {...};`. Scan for the marker in case the
        // token appears earlier in the page for some other reason.
        val marker = "WIZ_global_data"
        var searchFrom = 0
        var attempts = 0
        while (attempts < 5) {
            val markerIdx = html.indexOf(marker, searchFrom)
            if (markerIdx < 0) return null
            searchFrom = markerIdx + marker.length
            attempts++
            val eqIdx = html.indexOf('=', markerIdx)
            if (eqIdx < 0 || eqIdx - markerIdx > 200) continue
            val startIdx = html.indexOf('{', eqIdx)
            if (startIdx < 0 || startIdx - eqIdx > 200) continue
            try {
                val node = mapper.readTree(html.substring(startIdx))
                val at = node.path("SNlM0e").asText("").trim()
                if (at.isBlank()) continue
                val fsid = node.path("FdrFJe").asText("").trim()
                val bl = node.path("cfb2h").asText("").trim()
                // gpwc reads Im6cmf; Google Photos Toolkit reads eptZe (same value).
                val rawPath = node.path("Im6cmf").asText("").trim()
                    .ifBlank { node.path("eptZe").asText("").trim() }
                val path = normalizeRpcPath(rawPath)
                val email = node.path("oPEP7c").asText("").trim().takeIf { it.contains("@") }
                return Session(
                    at = at,
                    fsid = fsid,
                    bl = bl,
                    path = path,
                    email = email,
                    accountIndex = accountIndex,
                )
            } catch (e: Exception) {
                Log.d(TAG, "bootstrap parse attempt failed: ${e.message}")
            }
        }
        return null
    }

    private fun basePath(accountIndex: Int): String =
        if (accountIndex > 0) "/u/$accountIndex/" else "/"

    /** Normalizes `Im6cmf` (e.g. `/_/PhotosUi`) to a slash-prefixed path without trailing slash. */
    private fun normalizeRpcPath(raw: String): String {
        var p = raw.trim()
        if (p.isEmpty()) return "/_/PhotosUi"
        if (!p.startsWith("/")) p = "/$p"
        p = p.trimEnd('/')
        if (p.endsWith("/data/batchexecute")) p = p.removeSuffix("/data/batchexecute")
        if (p.endsWith("/data")) p = p.removeSuffix("/data")
        return p.ifEmpty { "/_/PhotosUi" }
    }

    // ------------------------------------------------------------------ RPC layer

    private suspend fun rpc(
        cookie: String,
        session: Session,
        userAgent: String,
        rpcId: String,
        data: Any?,
    ): JsonNode? {
        return try {
            val sourcePath = basePath(session.accountIndex)
            val payloadJson = mapper.writeValueAsString(data)
            val inner = nodes.arrayNode().apply {
                add(rpcId)
                add(payloadJson)
                addNull()
                add("generic")
            }
            val fReq = mapper.writeValueAsString(
                nodes.arrayNode().add(nodes.arrayNode().add(inner))
            )
            val url = "$BASE${session.path}/data/batchexecute"
            val params = linkedMapOf(
                "rpcids" to rpcId,
                "source-path" to sourcePath,
                "f.sid" to session.fsid,
                "bl" to session.bl,
                "rt" to "c",
            )
            val query = params.entries.joinToString("&") {
                "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}"
            }
            val headers = mapOf(
                "User-Agent" to userAgent,
                "Content-Type" to "application/x-www-form-urlencoded;charset=UTF-8",
                "X-Same-Domain" to "1",
                "Referer" to "$BASE$sourcePath",
                "Origin" to BASE,
                "Accept" to "*/*",
                "Accept-Language" to "en-US,en;q=0.9",
            )
            // Build the form body ourselves: NiceHttp sends maps with addEncoded(), which
            // mangles literal '+' characters in RPC payloads and CSRF tokens.
            val body = FormBody.Builder()
                .add("f.req", fReq)
                .add("at", session.at)
                .build()
            val response = GPHttp.post(
                url = "$url?$query",
                headers = headers,
                body = body,
                cookie = cookie,
                timeoutSeconds = 45L,
            ) ?: return null
            if (response.code !in 200..299) {
                Log.d(TAG, "rpc $rpcId http ${response.code}")
                return null
            }
            parseBatchexecute(response.body)
        } catch (e: Exception) {
            Log.d(TAG, "rpc $rpcId failed: ${e.message}")
            null
        }
    }

    private suspend fun rpcWithRetry(
        cookie: String,
        session: Session,
        userAgent: String,
        rpcId: String,
        data: Any?,
    ): JsonNode? {
        val first = rpc(cookie, session, userAgent, rpcId, data)
        if (first != null) return first
        // Session tokens (at / f.sid) can expire while the cookies stay valid: re-bootstrap once.
        val fresh = bootstrap(cookie, session.accountIndex, userAgent) ?: return null
        return rpc(cookie, fresh, userAgent, rpcId, data)
    }

    private fun parseBatchexecute(body: String): JsonNode? {
        for (rawLine in body.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || !line.startsWith("[") || !line.contains("wrb.fr")) continue
            try {
                val outer = mapper.readTree(line)
                if (!outer.isArray) continue
                for (entry in outer) {
                    if (!entry.isArray || entry.size() < 3) continue
                    if (entry.path(0).asText("") != "wrb.fr") continue
                    val payload = entry.path(2)
                    if (payload.isTextual) {
                        val text = payload.asText()
                        if (text.isBlank() || text == "null") return null
                        return mapper.readTree(text)
                    }
                    if (payload.isArray || payload.isObject) return payload
                }
            } catch (e: Exception) {
                Log.d(TAG, "batchexecute parse failed: ${e.message}")
            }
        }
        return null
    }

    // ------------------------------------------------------------------ public RPCs

    suspend fun albums(cookie: String, session: Session, pageId: String?, userAgent: String): AlbumsPage {
        return try {
            val data = listOf(pageId, null, null, null, 1, null, null, 100, listOf(2), 5)
            val root = rpcWithRetry(cookie, session, userAgent, "Z5xsfc", data) ?: return AlbumsPage()
            val albumsNode = root.path(0)
            val albums = mutableListOf<Album>()
            if (albumsNode.isArray) {
                for (item in albumsNode) parseAlbum(item)?.let { albums.add(it) }
            }
            AlbumsPage(albums = albums, next = nodeText(root.path(1)))
        } catch (e: Exception) {
            Log.d(TAG, "albums failed: ${e.message}")
            AlbumsPage()
        }
    }

    suspend fun albumPage(
        cookie: String,
        session: Session,
        albumKey: String,
        authKey: String?,
        pageId: String?,
        userAgent: String,
    ): AlbumPage {
        return try {
            val data = listOf(albumKey, pageId, null, authKey)
            val root = rpcWithRetry(cookie, session, userAgent, "snAcKc", data) ?: return AlbumPage()
            val items = parseMediaItems(root.path(1))
            val next = nodeText(root.path(2))
            val details = root.path(3)
            val title = when {
                details.isArray && details.size() > 1 -> details.path(1).asText("").trim()
                details.isTextual -> details.asText("").trim()
                else -> ""
            }.takeIf { it.isNotBlank() }
            AlbumPage(items = items, next = next, title = title)
        } catch (e: Exception) {
            Log.d(TAG, "albumPage failed: ${e.message}")
            AlbumPage()
        }
    }

    suspend fun timeline(
        cookie: String,
        session: Session,
        pageId: String?,
        timestamp: Long?,
        userAgent: String,
        pageSize: Int = 200,
    ): TimelinePage {
        return try {
            val data = listOf(pageId, timestamp, pageSize, null, 1, 3)
            val root = rpcWithRetry(cookie, session, userAgent, "lcxiM", data) ?: return TimelinePage()
            val items = parseMediaItems(root.path(0))
            val next = nodeText(root.path(1))
            val last = if (root.path(2).isNumber) root.path(2).asLong() else null
            TimelinePage(items = items, next = next, lastTimestamp = last)
        } catch (e: Exception) {
            Log.d(TAG, "timeline failed: ${e.message}")
            TimelinePage()
        }
    }

    suspend fun search(
        cookie: String,
        session: Session,
        query: String,
        pageId: String?,
        userAgent: String,
        pageSize: Int = 200,
    ): TimelinePage {
        return try {
            val data = listOf(query, null, pageId)
            val root = rpcWithRetry(cookie, session, userAgent, "EzkLib", data) ?: return TimelinePage()
            val items = parseMediaItems(root.path(0))
            val next = nodeText(root.path(1))
            TimelinePage(items = items, next = next, lastTimestamp = null)
        } catch (e: Exception) {
            Log.d(TAG, "search failed: ${e.message}")
            TimelinePage()
        }
    }

    suspend fun itemInfo(
        cookie: String,
        session: Session,
        mediaKey: String,
        albumKey: String?,
        authKey: String?,
        userAgent: String,
    ): ItemInfo? {
        return try {
            val data = listOf(mediaKey, null, authKey, null, albumKey)
            val root = rpcWithRetry(cookie, session, userAgent, "VrseUb", data) ?: return null
            parseItemInfo(root)
        } catch (e: Exception) {
            Log.d(TAG, "itemInfo failed: ${e.message}")
            null
        }
    }

    private fun parseItemInfo(root: JsonNode): ItemInfo {
        val itemData = root.path(0)
        val key = if (itemData.isArray) nodeText(itemData.path(0)) else null
        val downloadUrl = stringOrNull(root.path(1))
        val originalUrl = stringOrNull(root.path(7))

        var duration: Long? = null
        var liveUrl: String? = null
        // Duration/live-photo metadata is nested inside the media item array
        // (e.g. root[0][15][-1]), so search the response recursively.
        val meta = findObjectDeep(root, setOf("76647426", "146008172"))
        if (meta != null) {
            if (meta.has("76647426")) {
                val v = meta.get("76647426")
                val raw = when {
                    v.isArray && v.size() > 0 && v.path(0).isNumber -> v.path(0).asLong()
                    v.isNumber -> v.asLong()
                    else -> null
                }
                duration = durationMillis(raw)
            }
            if (meta.has("146008172")) {
                val v = meta.get("146008172")
                if (v.isArray && v.size() > 3) liveUrl = stringOrNull(v.path(3))
            }
        }
        return ItemInfo(
            key = key,
            downloadUrl = downloadUrl,
            downloadOriginalUrl = originalUrl,
            durationMs = duration,
            livePhotoVideoUrl = liveUrl,
        )
    }

    /** Direct download URL fallback (`pLFTfd`) for the first media key. */
    suspend fun downloadUrl(
        cookie: String,
        session: Session,
        mediaKeys: List<String>,
        authKey: String?,
        userAgent: String,
    ): String? {
        if (mediaKeys.isEmpty()) return null
        return try {
            val data = listOf(mediaKeys, null, null, 1)
            val root = rpcWithRetry(cookie, session, userAgent, "pLFTfd", data) ?: return null
            val direct = stringOrNull(root.path(0))
            if (direct != null) return direct
            findFirstUrl(root)
        } catch (e: Exception) {
            Log.d(TAG, "downloadUrl failed: ${e.message}")
            null
        }
    }

    /** Best-effort file names for media keys (`EWgK9e`). Empty map on failure. */
    suspend fun fileNames(
        cookie: String,
        session: Session,
        mediaKeys: List<String>,
        userAgent: String,
    ): Map<String, String> {
        val clean = mediaKeys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return emptyMap()
        // Chunks run concurrently; cap the work so huge albums still load quickly
        // (remaining episodes simply fall back to generated titles).
        val chunks = clean.chunked(50).take(8)
        val parts = coroutineScope {
            chunks.map { chunk ->
                async {
                    try {
                        val data = buildBatchInfoPayload(chunk)
                        val root = rpcWithRetry(cookie, session, userAgent, "EWgK9e", data)
                        val itemsNode = root?.path(0)?.path(1)
                        val out = linkedMapOf<String, String>()
                        if (itemsNode != null && itemsNode.isArray) {
                            for (item in itemsNode) {
                                val key = item.path(0).asText("").trim()
                                val name = item.path(1).path(3).asText("").trim()
                                if (key.isNotEmpty() && name.isNotEmpty()) out[key] = name
                            }
                        }
                        out
                    } catch (e: Exception) {
                        Log.d(TAG, "fileNames chunk failed: ${e.message}")
                        emptyMap()
                    }
                }
            }.awaitAll()
        }
        val result = linkedMapOf<String, String>()
        for (part in parts) result.putAll(part)
        return result
    }

    private fun buildBatchInfoPayload(chunk: List<String>): ArrayNode {
        val keys = nodes.arrayNode()
        for (k in chunk) keys.add(nodes.arrayNode().add(k))
        val keysWrapped = nodes.arrayNode().add(keys)

        val opts = nodes.arrayNode()
        repeat(24) { opts.addNull() }
        opts.add(nodes.arrayNode())
        repeat(10) { opts.addNull() }
        opts.add(nodes.arrayNode())
        // Reference shape: [[[[key]], [opts]]] (one wrapper array around the options list).
        val optsWrapped = nodes.arrayNode().add(opts)

        val inner = nodes.arrayNode().add(keysWrapped).add(optsWrapped)
        return nodes.arrayNode().add(inner)
    }

    // ------------------------------------------------------------------ parsing helpers

    private fun parseAlbum(node: JsonNode): Album? {
        if (!node.isArray || node.size() == 0) return null
        val key = node.path(0).asText("").trim()
        if (key.isBlank()) return null
        val thumbNode = node.path(1)
        val thumb = if (thumbNode.isArray) {
            thumbNode.path(0).asText("").trim()
        } else {
            thumbNode.asText("").trim()
        }.takeIf { it.isNotBlank() }
        val meta = findObjectWithKey(node, "72930366")?.get("72930366")
        var title = ""
        var count: Int? = null
        var isShared = false
        var authKey: String? = null
        if (meta != null && meta.isArray) {
            title = meta.path(1).asText("").trim()
            if (meta.path(3).isNumber) count = meta.path(3).asInt()
            isShared = meta.path(4).asBoolean(false)
            authKey = meta.path(5).asText("").trim().takeIf { it.isNotBlank() }
        }
        return Album(
            key = key,
            title = title.ifBlank { "Album" },
            authKey = authKey,
            thumb = thumb,
            count = count,
            isShared = isShared,
        )
    }

    private fun parseMediaItems(node: JsonNode): List<MediaItem> {
        if (node == null || !node.isArray) return emptyList()
        val result = mutableListOf<MediaItem>()
        for (item in node) parseMediaItem(item)?.let { result.add(it) }
        return result
    }

    private fun parseMediaItem(node: JsonNode): MediaItem? {
        if (!node.isArray || node.size() == 0) return null
        val key = node.path(0).asText("").trim()
        if (key.isBlank()) return null

        val thumbNode = node.path(1)
        val thumb: String?
        var width: Int? = null
        var height: Int? = null
        if (thumbNode.isArray) {
            thumb = thumbNode.path(0).asText("").trim().takeIf { it.isNotBlank() }
            width = thumbNode.path(1).asInt().takeIf { it > 0 }
            height = thumbNode.path(2).asInt().takeIf { it > 0 }
        } else {
            thumb = thumbNode.asText("").trim().takeIf { it.isNotBlank() }
        }
        val timestampRaw = if (node.path(2).isNumber) node.path(2).asLong() else null
        val dedupKey = node.path(3).asText("").trim().takeIf { it.isNotBlank() }

        var durationMs: Long? = null
        var isLivePhoto = false
        val meta = findObjectWithKey(node, "76647426") ?: findObjectWithKey(node, "146008172")
        if (meta != null) {
            if (meta.has("76647426")) {
                val v = meta.get("76647426")
                val raw = when {
                    v.isArray && v.size() > 0 && v.path(0).isNumber -> v.path(0).asLong()
                    v.isNumber -> v.asLong()
                    else -> null
                }
                durationMs = durationMillis(raw)
            }
            if (meta.has("146008172")) isLivePhoto = true
        }
        return MediaItem(
            key = key,
            dedupKey = dedupKey,
            thumb = thumb,
            width = width,
            height = height,
            timestampMs = timestampMillis(timestampRaw),
            durationMs = durationMs,
            isLivePhoto = isLivePhoto,
        )
    }

    private fun findObjectWithKey(node: JsonNode, key: String): JsonNode? {
        if (!node.isArray) return null
        for (i in node.size() - 1 downTo 0) {
            val el = node.get(i)
            if (el != null && el.isObject && el.has(key)) return el
        }
        return null
    }

    /** Recursively finds the first object that contains any of [keys]. */
    private fun findObjectDeep(node: JsonNode?, keys: Set<String>): JsonNode? {
        if (node == null || node.isNull || node.isMissingNode) return null
        if (node.isObject) {
            for (key in keys) if (node.has(key)) return node
            val children = node.elements()
            while (children.hasNext()) {
                findObjectDeep(children.next(), keys)?.let { return it }
            }
            return null
        }
        if (node.isArray) {
            for (child in node) {
                findObjectDeep(child, keys)?.let { return it }
            }
        }
        return null
    }

    private fun nodeText(node: JsonNode?): String? {
        if (node == null || node.isMissingNode || node.isNull) return null
        val text = when {
            node.isTextual -> node.asText()
            node.isNumber -> node.asText()
            node.isArray && node.size() > 0 -> node.path(0).asText("")
            else -> ""
        }
        val trimmed = text.trim()
        return trimmed.takeIf { it.isNotEmpty() && it != "null" }
    }

    private fun stringOrNull(node: JsonNode?): String? {
        if (node == null || node.isMissingNode || node.isNull) return null
        val text = when {
            node.isTextual -> node.asText()
            node.isNumber -> node.asText()
            node.isArray && node.size() > 0 -> {
                val first = node.path(0)
                if (first.isTextual) first.asText() else ""
            }
            else -> ""
        }.trim()
        if (text.isEmpty() || text == "null") return null
        return when {
            text.startsWith("http://") || text.startsWith("https://") -> text
            text.startsWith("//") -> "https:$text"
            else -> text
        }
    }

    private fun findFirstUrl(node: JsonNode?): String? {
        if (node == null || node.isMissingNode || node.isNull) return null
        if (node.isTextual) {
            val text = node.asText().trim()
            if (text.startsWith("http://") || text.startsWith("https://") || text.startsWith("//")) {
                return if (text.startsWith("//")) "https:$text" else text
            }
            return null
        }
        if (node.isArray || node.isObject) {
            for (child in node) {
                findFirstUrl(child)?.let { return it }
            }
        }
        return null
    }

    // ------------------------------------------------------------------ URL / value helpers

    fun headers(
        cookie: String,
        userAgent: String,
        referer: String = "$BASE/",
    ): Map<String, String> = mapOf(
        "Cookie" to cookie,
        "User-Agent" to userAgent,
        "Referer" to referer,
        "Accept" to "*/*",
    )

    /** Strips the `=w1920-h1080` style size suffix (and any query) from a lh3 thumbnail URL. */
    fun mediaBase(thumb: String?): String? {
        val url = thumb?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!url.contains("googleusercontent.com")) return url
        val core = url.substringBefore('?')
        val eq = core.lastIndexOf('=')
        if (eq <= "https://".length) return core
        val suffix = core.substring(eq + 1)
        if (suffix.isEmpty()) return core
        if (!suffix.all { it.isLetterOrDigit() || it == '-' }) return core
        return core.substring(0, eq)
    }

    /** Appends a suffix such as `=m22`, `=dv`, `=w640-h360` to a media base URL. */
    fun withSuffix(thumb: String?, suffix: String): String? {
        val base = mediaBase(thumb) ?: return null
        return base + suffix
    }

    /** Normalizes Google Photos timestamps (s / ms / us) to epoch milliseconds. */
    fun timestampMillis(raw: Long?): Long? {
        if (raw == null || raw <= 0L) return null
        return when {
            raw >= 100_000_000_000_000L -> raw / 1000L // microseconds
            raw >= 100_000_000_000L -> raw            // already milliseconds
            else -> raw * 1000L                        // seconds
        }
    }

    /** Normalizes Google Photos video duration values to milliseconds. */
    fun durationMillis(raw: Long?): Long? {
        if (raw == null || raw <= 0L) return null
        return when {
            raw > 86_400_000L -> raw / 1000L // microseconds (or wildly out of range)
            else -> raw
        }
    }
}
