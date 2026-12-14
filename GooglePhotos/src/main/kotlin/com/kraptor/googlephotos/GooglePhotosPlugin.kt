package com.kraptor.googlephotos

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class GooglePhotosPlugin : Plugin() {
    override fun load(context: Context) {
        // init() also remembers the host Activity so the "Sign in to Google Photos"
        // tile can open the login dialog directly.
        GPAuth.init(context)
        registerMainAPI(GooglePhotos())
        this.openSettings = { ctx ->
            GPAuth.showSettings(ctx) {
                GPAuth.requestHomeReload()
            }
        }
    }
}
