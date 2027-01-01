package com.gokberkeren.detayplus

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DetayPlusPlugin : Plugin() {

    private var hook: ResultBadgeStripHook? = null
    private var engine: DetayMetaEngine? = null

    override fun load(context: Context) {
        val prefs = DetayPrefs(context)
        val metaEngine = DetayMetaEngine()
        engine = metaEngine

        val badgeHook = ResultBadgeStripHook(prefs, metaEngine)
        hook = badgeHook

        val app = context.applicationContext as? Application
        // CloudStream passes applicationContext to Plugin.load(); fall back to CommonActivity.activity
        // so the hook attaches immediately without requiring an app restart!
        val initialAct = resolveActivity(context)
        if (app != null) {
            badgeHook.register(app, initialAct)
        }

        openSettings = { ctx ->
            val targetAct = badgeHook.currentActivity() ?: resolveActivity(ctx)
            if (targetAct != null && !targetAct.isFinishing && !targetAct.isDestroyed) {
                DetaySettingsDialog.show(targetAct, prefs) {
                    badgeHook.refreshStyle()
                }
            }
        }

        Log.i(TAG, "DetayPlus v6 loaded (initialAct=${initialAct != null})")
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
        Log.i(TAG, "DetayPlus unloaded")
    }

    companion object {
        private const val TAG = "DetayPlus"
    }
}
