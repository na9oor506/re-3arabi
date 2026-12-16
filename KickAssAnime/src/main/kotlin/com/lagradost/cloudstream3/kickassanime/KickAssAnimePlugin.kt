package com.lagradost.cloudstream3.kickassanime

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class KickAssAnimePlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(KickAssAnimeProvider())
    }
}
