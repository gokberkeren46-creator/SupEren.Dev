package com.gokberkeren.izlemegunlugu

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import java.util.concurrent.ConcurrentHashMap

@CloudstreamPlugin
class IzlemeGunluguPlugin : Plugin() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var prefs: GunlukPrefs? = null
    private var store: WatchLogStore? = null
    private var tracker: WatchTrackerHook? = null

    @Volatile
    private var unloaded: Boolean = false

    override fun load(context: Context) {
        unloaded = false
        val privUrl = decodeB64(BuildConfig.PRIVATE_FIREBASE_URL_B64)
        val privCode = decodeB64(BuildConfig.PRIVATE_SHORT_CODE_B64)

        val gunlukPrefs = GunlukPrefs(context, privUrl, privCode)
        val logStore = WatchLogStore(context, gunlukPrefs)
        val hook = WatchTrackerHook(logStore)

        prefs = gunlukPrefs
        store = logStore
        tracker = hook

        val app = context.applicationContext as? Application
        val initialAct = resolveActivity(context)
        if (app != null) {
            hook.register(app, initialAct)
        }

        registerSupErenDockBridge()

        openSettings = { ctx ->
            val act = hook.currentActivity() ?: resolveActivity(ctx)
            if (act != null && !act.isFinishing && !act.isDestroyed) {
                GunlukDialog.show(act, gunlukPrefs, logStore)
            }
        }

        Log.i(TAG, "İzleme Günlüğü v4 loaded (initialAct=${initialAct != null})")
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
        unloaded = true
        unregisterSupErenDockBridge()
        tracker?.unregister()
        tracker = null
        store = null
        prefs = null
        Log.i(TAG, "İzleme Günlüğü unloaded")
    }

    private fun openDialogOnMain() {
        mainHandler.post {
            if (unloaded) return@post
            val act = tracker?.currentActivity() ?: try {
                CommonActivity.activity
            } catch (_: Throwable) {
                null
            } ?: return@post
            val p = prefs ?: return@post
            val s = store ?: return@post
            GunlukDialog.show(act, p, s)
        }
    }

    private fun registerSupErenDockBridge() {
        val map = ConcurrentHashMap<String, Any>()
        map["title"] = "Günlük"
        map["action"] = Runnable { openDialogOnMain() }
        System.getProperties()[PROP_WATCHLOG_ACTION] = map
        notifyDockRefresh()
    }

    private fun unregisterSupErenDockBridge() {
        System.getProperties().remove(PROP_WATCHLOG_ACTION)
        notifyDockRefresh()
    }

    private fun notifyDockRefresh() {
        val refresher = System.getProperties()[PROP_DOCK_REFRESH] as? Runnable
        if (refresher != null) {
            mainHandler.post { try { refresher.run() } catch (_: Throwable) {} }
        }
    }

    private fun decodeB64(b64: String): String {
        if (b64.isBlank()) return ""
        return try {
            String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Throwable) {
            ""
        }
    }

    companion object {
        private const val TAG = "IzlemeGunlugu"
        private const val PROP_WATCHLOG_ACTION = "superen.dock.watchlog_action"
        private const val PROP_DOCK_REFRESH = "superen.dock.refresh"
    }
}
