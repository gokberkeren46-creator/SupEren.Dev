package com.gokberkeren.kendisunucum

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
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
        val scanner = MediaCatalogScanner(context, prefs, enricher)

        enricherRef = enricher
        scannerRef = scanner

        registerMainAPI(KendiSunucumProvider(prefs, scanner, enricher))

        openSettings = { ctx ->
            val act = resolveActivity(ctx)
            if (act != null && !act.isFinishing && !act.isDestroyed) {
                KendiSunucumSettingsDialog.show(act, prefs, scanner)
            }
        }

        Log.i(TAG, "Depo.Ren v11 loaded")
    }

    private fun resolveActivity(ctx: Context?): Activity? {
        var cur = ctx
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur.takeIf { !it.isFinishing && !it.isDestroyed }
            cur = cur.baseContext
        }
        return try {
            CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }
        } catch (_: Throwable) {
            null
        }
    }

    override fun beforeUnload() {
        scannerRef?.invalidateCache()
        scannerRef = null
        enricherRef?.clear()
        enricherRef = null
        Log.i(TAG, "Depo.Ren unloaded")
    }

    companion object {
        private const val TAG = "KendiSunucum"
    }
}
