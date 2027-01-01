package com.gokberkeren.superentema

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class SupErenTemaPlugin : Plugin() {

    private var hook: FloatingDockHook? = null

    override fun load(context: Context) {
        val prefs = TemaPrefs(context)
        val dockHook = FloatingDockHook(prefs)
        hook = dockHook

        val app = context.applicationContext as? Application
        val activity = resolveActivity(context)
        if (app != null) {
            dockHook.register(app, activity)
        } else {
            Log.w(TAG, "Application context unavailable")
        }

        openSettings = { ctx ->
            val targetAct = dockHook.currentActivity() ?: resolveActivity(ctx)
            if (targetAct != null && !targetAct.isFinishing && !targetAct.isDestroyed) {
                TemaSettingsDialog.show(targetAct, prefs, dockHook.isTvMode(targetAct)) {
                    dockHook.refreshTheme()
                }
            }
        }

        Log.i(TAG, "SupEren v2.0 (v12) loaded")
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
        Log.i(TAG, "SupEren v2.0 unloaded")
    }

    companion object {
        private const val TAG = "SupErenTema"
    }
}
