package com.kraptor.googlephotos

import com.lagradost.api.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Minimal HTTP client owned by this plugin.
 *
 * The host apps expose `com.lagradost.cloudstream3.app`, a shared OkHttp client.
 * On at least one host (Kototoro) that stack drops the `Cookie` header: diagnostics
 * showed a probe cookie never reaching an echo server, and Google served the
 * signed-out "about" page even for a cookie set that works from a normal client.
 *
 * Every Google request that carries session cookies therefore goes through this
 * client, which only knows the headers set here.
 */
object GPHttp {
    private const val TAG = "GooglePhotos"

    class Result(
        val code: Int,
        val url: String,
        val body: String,
        val headers: Map<String, String>,
    ) {
        fun header(name: String): String? = headers[name.lowercase(Locale.US)]
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    suspend fun get(
        url: String,
        headers: Map<String, String>,
        cookie: String? = null,
        timeoutSeconds: Long = 30L,
    ): Result? = withContext(Dispatchers.IO) {
        try {
            execute(Request.Builder().url(url).get(), headers, cookie, timeoutSeconds)
        } catch (e: Exception) {
            Log.d(TAG, "http get failed: ${e.javaClass.simpleName} ${e.message}")
            null
        } catch (e: LinkageError) {
            Log.d(TAG, "http stack unavailable: ${e.message}")
            null
        }
    }

    suspend fun post(
        url: String,
        headers: Map<String, String>,
        body: RequestBody,
        cookie: String? = null,
        timeoutSeconds: Long = 45L,
    ): Result? = withContext(Dispatchers.IO) {
        try {
            execute(Request.Builder().url(url).post(body), headers, cookie, timeoutSeconds)
        } catch (e: Exception) {
            Log.d(TAG, "http post failed: ${e.javaClass.simpleName} ${e.message}")
            null
        } catch (e: LinkageError) {
            Log.d(TAG, "http stack unavailable: ${e.message}")
            null
        }
    }

    private fun execute(
        builder: Request.Builder,
        headers: Map<String, String>,
        cookie: String?,
        timeoutSeconds: Long,
    ): Result {
        headers.forEach { (key, value) ->
            if (!key.equals("Cookie", ignoreCase = true)) builder.header(key, value)
        }
        if (!cookie.isNullOrBlank()) builder.header("Cookie", cookie)
        val call = client.newBuilder()
            .callTimeout(timeoutSeconds.coerceAtLeast(5L), TimeUnit.SECONDS)
            .build()
            .newCall(builder.build())
        call.execute().use { response ->
            val text = try {
                response.body.string()
            } catch (e: Exception) {
                Log.d(TAG, "http body read failed: ${e.message}")
                ""
            }
            val headerMap = LinkedHashMap<String, String>()
            for (name in response.headers.names()) {
                headerMap[name.lowercase(Locale.US)] = response.headers.values(name).joinToString(", ")
            }
            return Result(response.code, response.request.url.toString(), text, headerMap)
        }
    }
}
