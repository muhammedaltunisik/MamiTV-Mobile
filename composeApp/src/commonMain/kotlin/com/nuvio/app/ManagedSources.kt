package com.nuvio.app

import androidx.compose.runtime.staticCompositionLocalOf
import com.nuvio.app.features.plugins.PluginScraper
import kotlin.concurrent.Volatile

internal val LocalLiveLauncher = staticCompositionLocalOf<((Boolean) -> Unit)?> { null }

// These sources are device-local. Never put private configuration into profile sync.
internal object ManagedSources {
    @Volatile var scanSeconds = 40
    @Volatile var report: (String) -> Unit = {}
    @Volatile var catalogs = emptyList<String>()
    @Volatile var manifest: suspend (String) -> String = { error("Katalog hazır değil") }
    @Volatile var entries: List<PluginScraper> = emptyList()
    @Volatile var resolve: suspend (PluginScraper) -> String = { error("Kaynak hazır değil") }

    fun additional(installed: List<PluginScraper>, type: String): List<PluginScraper> {
        val known = installed.flatMap {
            listOf(it.id.substringAfterLast(':'), it.filename.substringAfterLast('/').substringBefore('.'), it.name)
        }.map { it.lowercase() }.toSet()
        return entries.filter { it.supportsType(type) &&
            it.id.substringAfterLast(':').lowercase() !in known && it.name.lowercase() !in known }
    }
}
