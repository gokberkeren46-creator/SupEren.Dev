package com.gokberkeren.kendisunucum

import android.app.Activity
import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class KendiSunucumPlugin : Plugin() {

    private var scannerRef: MediaCatalogScanner? = null
    private var enricherRef: TmdbPosterEnricher? = null

    override fun load(context: Context) {
        val prefs = KendiSunucumPrefs(context)
        val enricher = TmdbPosterEnricher()
        val scanner = MediaCatalogScanner(prefs, enricher)

        enricherRef = enricher
        scannerRef = scanner

        registerMainAPI(KendiSunucumProvider(prefs, scanner, enricher))

        openSettings = { ctx ->
            val act = (ctx as? Activity) ?: try {
                CommonActivity.activity
            } catch (_: Throwable) {
                null
            }
            if (act != null) {
                KendiSunucumSettingsDialog.show(act, prefs, scanner)
            }
        }

        Log.i(TAG, "Kendi Sunucum v1 loaded")
    }

    override fun beforeUnload() {
        scannerRef?.invalidateCache()
        scannerRef = null
        enricherRef?.clear()
        enricherRef = null
        Log.i(TAG, "Kendi Sunucum unloaded")
    }

    companion object {
        private const val TAG = "KendiSunucum"
    }
}
