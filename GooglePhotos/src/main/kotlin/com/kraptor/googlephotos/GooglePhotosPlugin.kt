package com.kraptor.googlephotos

import android.content.Context
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class GooglePhotosPlugin : Plugin() {
    override fun load(context: Context) {
        GPAuth.init(context)
        registerMainAPI(GooglePhotos())
        this.openSettings = { ctx ->
            GPAuth.showSettings(ctx) {
                MainActivity.reloadHomeEvent.invoke(true)
            }
        }
    }
}
