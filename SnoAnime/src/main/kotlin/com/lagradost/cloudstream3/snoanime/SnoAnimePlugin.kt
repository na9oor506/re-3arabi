package com.lagradost.cloudstream3.snoanime

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class SnoAnimePlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(SnoAnimeProvider())
    }
}
