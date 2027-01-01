package com.gokberkeren.fragmanizle

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FragmanIzlePlugin : Plugin() {

    private var hook: ResultTrailerHook? = null
    private var engine: TrailerSearchEngine? = null

    override fun load(context: Context) {
        val prefs = FragmanPrefs(context)
        val searchEngine = TrailerSearchEngine()
        engine = searchEngine

        val trailerHook = ResultTrailerHook(prefs, searchEngine)
        hook = trailerHook

        val app = context.applicationContext as? Application
        val initialAct = resolveActivity(context)
        if (app != null) {
            trailerHook.register(app, initialAct)
        }

        openSettings = { ctx ->
            val targetAct = trailerHook.currentActivity() ?: resolveActivity(ctx)
            if (targetAct != null && !targetAct.isFinishing && !targetAct.isDestroyed) {
                FragmanSettingsDialog.show(targetAct, prefs) {
                    trailerHook.refreshVisibility()
                }
            }
        }

        Log.i(TAG, "FragmanIzle v5 loaded")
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
        hook?.unregister()
        hook = null
        engine?.clear()
        engine = null
        Log.i(TAG, "FragmanIzle unloaded")
    }

    companion object {
        private const val TAG = "FragmanIzle"
    }
}
