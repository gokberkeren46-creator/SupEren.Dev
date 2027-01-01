package com.gokberkeren.suregosterge

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class SureGostergePlugin : Plugin() {

    private var hook: TimeOverlayHook? = null

    override fun load(context: Context) {
        val prefs = SurePrefs(context)
        val overlayHook = TimeOverlayHook(prefs)
        hook = overlayHook

        val app = context.applicationContext as? Application
        val activity = resolveActivity(context)
        if (app != null) {
            overlayHook.register(app, activity)
        } else {
            Log.w(TAG, "Application context unavailable; overlay hook inactive")
        }

        openSettings = { ctx ->
            val targetAct = overlayHook.currentActivity() ?: resolveActivity(ctx)
            if (targetAct != null && !targetAct.isFinishing && !targetAct.isDestroyed) {
                SureSettingsDialog.show(targetAct, prefs) {
                    overlayHook.refreshStyle()
                }
            }
        }

        Log.i(TAG, "Gosterge v8 loaded")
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
        Log.i(TAG, "Gosterge unloaded")
    }

    companion object {
        private const val TAG = "SureGosterge"
    }
}
