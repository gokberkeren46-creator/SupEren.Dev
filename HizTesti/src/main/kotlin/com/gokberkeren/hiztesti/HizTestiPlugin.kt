package com.gokberkeren.hiztesti

import android.app.Activity
import android.app.Application
import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HizTestiPlugin : Plugin() {

    private var hook: PlayerSpeedTestHook? = null

    override fun load(context: Context) {
        val engine = SpeedProbeEngine()
        val speedHook = PlayerSpeedTestHook(engine)
        hook = speedHook

        val app = context.applicationContext as? Application
        val initialAct = (context as? Activity) ?: try {
            CommonActivity.activity
        } catch (_: Throwable) {
            null
        }
        if (app != null) {
            speedHook.register(app, initialAct)
        }

        Log.i(TAG, "HizTesti v1 loaded")
    }

    override fun beforeUnload() {
        hook?.unregister()
        hook = null
        Log.i(TAG, "HizTesti unloaded")
    }

    companion object {
        private const val TAG = "HizTesti"
    }
}
