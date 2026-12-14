package com.kraptor.googlephotos

import android.content.Context
import com.lagradost.api.Log
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

private const val TAG = "GooglePhotosPlugin"

@CloudstreamPlugin
class GooglePhotosPlugin : Plugin() {
    override fun load(context: Context) {
        GPAuth.init(context)
        registerMainAPI(GooglePhotos())
        this.openSettings = { ctx ->
            GPAuth.showSettings(ctx) {
                requestHomeReload()
            }
        }
    }

    /**
     * Best-effort home refresh after signing in.
     *
     * Done through reflection on purpose: referencing `MainActivity`/`utils.Event`
     * directly makes current CloudStream builds refuse to install the plugin
     * ("depends on unsupported Cloudstream host classes"). Those are host internals,
     * so a string lookup keeps the plugin ABI-clean and simply no-ops if the host
     * version does not expose the event anymore.
     */
    private fun requestHomeReload() {
        try {
            val activityClass = Class.forName("com.lagradost.cloudstream3.MainActivity")
            val companion = activityClass.getField("Companion").get(null)
            val event = companion.javaClass
                .getMethod("getReloadHomeEvent")
                .invoke(companion)
            event?.javaClass
                ?.getMethod("invoke", Any::class.java)
                ?.invoke(event, true)
        } catch (e: Throwable) {
            // Not fatal: the user can pull-to-refresh/reopen home manually.
            Log.d(TAG, "home reload event unavailable: ${e.javaClass.simpleName}")
        }
    }
}
