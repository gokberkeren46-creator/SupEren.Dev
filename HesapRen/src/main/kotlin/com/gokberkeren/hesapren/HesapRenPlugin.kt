package com.gokberkeren.hesapren

import android.app.Activity
import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HesapRenPlugin : Plugin() {

    private var prefsRef: HesapPrefs? = null
    private var engineRef: HesapSyncEngine? = null

    override fun load(context: Context) {
        val prefs = HesapPrefs(context)
        val engine = HesapSyncEngine(context, prefs)
        prefsRef = prefs
        engineRef = engine

        openSettings = { ctx ->
            val act = (ctx as? Activity) ?: try {
                CommonActivity.activity
            } catch (_: Throwable) {
                null
            }
            if (act != null) {
                HesapDialog.show(act, prefs, engine)
            }
        }

        Log.i(TAG, "Hesap.Ren v1 loaded")
    }

    override fun beforeUnload() {
        prefsRef = null
        engineRef = null
        Log.i(TAG, "Hesap.Ren unloaded")
    }

    companion object {
        private const val TAG = "HesapRen"
    }
}
