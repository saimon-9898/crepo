package com.kraptor

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class WowXXXPlugin : Plugin() {
    override fun load() {
        registerMainAPI(WowXXX())
    }
}
