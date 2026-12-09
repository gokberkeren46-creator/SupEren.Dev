package com.gokberkeren.maraton

import android.app.Activity
import android.app.Application
import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MaratonPlugin : Plugin() {

    private var hook: MaratonResultHook? = null
    private var resolver: MaratonRuntimeResolver? = null

    override fun load(context: Context) {
        val prefs = MaratonPrefs(context)
        val runtimeResolver = MaratonRuntimeResolver()
        resolver = runtimeResolver

        val resultHook = MaratonResultHook(prefs, runtimeResolver)
        hook = resultHook

        val app = context.applicationContext as? Application
        val initialAct = (context as? Activity) ?: try {
            CommonActivity.activity
        } catch (_: Throwable) {
            null
        }
        if (app != null) {
            resultHook.register(app, initialAct)
        }

        openSettings = { ctx ->
            val targetAct = resultHook.currentActivity() ?: (ctx as? Activity) ?: try {
                CommonActivity.activity
            } catch (_: Throwable) {
                null
            }
            if (targetAct != null) {
                MaratonSettingsDialog.show(targetAct, prefs) {
                    resultHook.refresh()
                }
            }
        }

        Log.i(TAG, "Maraton v1 loaded (initialAct=${initialAct != null})")
    }

    override fun beforeUnload() {
        hook?.unregister()
        hook = null
        resolver?.clear()
        resolver = null
        Log.i(TAG, "Maraton unloaded")
    }

    companion object {
        private const val TAG = "Maraton"
    }
}
