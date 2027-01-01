package com.gokberkeren.hesapren

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.plugins.PluginManager
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

@CloudstreamPlugin
class HesapRenPlugin : Plugin() {

    private var prefsRef: HesapPrefs? = null
    private var engineRef: HesapSyncEngine? = null
    private var scope: CoroutineScope? = null
    private var autoJob: Job? = null

    override fun load(context: Context) {
        val appContext = context.applicationContext
        val prefs = HesapPrefs(appContext)
        val engine = HesapSyncEngine(appContext, prefs)
        val pluginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        prefsRef = prefs
        engineRef = engine
        scope = pluginScope

        openSettings = { ctx ->
            val act = resolveActivity(ctx)
            if (act != null && !act.isFinishing && !act.isDestroyed) {
                HesapDialog.show(act, prefs, engine)
            }
        }

        // Purge retired plugins (HizliKaynak, BitrateGoster, IntroAtla, HizTesti) if leftover on device
        pluginScope.launch {
            try {
                for (p in PluginManager.getPluginsOnline()) {
                    if (HesapSyncEngine.isDeprecatedPlugin(p.internalName, p.filePath)) {
                        PluginManager.deletePlugin(File(p.filePath))
                        Log.i(TAG, "Removed deprecated online plugin: ${p.internalName}")
                    }
                }
                for (p in PluginManager.getPluginsLocal()) {
                    if (HesapSyncEngine.isDeprecatedPlugin(p.internalName, p.filePath)) {
                        PluginManager.deletePlugin(File(p.filePath))
                        Log.i(TAG, "Removed deprecated local plugin: ${p.internalName}")
                    }
                }
            } catch (_: Throwable) {}
        }

        // Run once per CloudStream app launch if enabled & configured
        if (prefs.autoBackupOnStart && prefs.isConfigured() && ranThisSession.compareAndSet(false, true)) {
            autoJob = pluginScope.launch {
                delay(10_000L)
                if (!prefs.autoBackupOnStart || !prefs.isConfigured()) return@launch
                val outcome = engine.autoBackupIfNeeded()
                Log.i(TAG, "Auto-backup (${outcome.deviceName}): uploaded=${outcome.uploaded}, reason=${outcome.reason}")
                if (outcome.uploaded) {
                    Handler(Looper.getMainLooper()).post {
                        try {
                            val tag = if (outcome.changedSummary.isNotBlank()) " [${outcome.changedSummary}]" else ""
                            Toast.makeText(
                                appContext,
                                "☁️ Hesap.Ren (${outcome.deviceName}) yedeği güncellendi$tag",
                                Toast.LENGTH_SHORT
                            ).show()
                        } catch (_: Throwable) {}
                    }
                }
            }
        }

        Log.i(TAG, "Hesap.Ren v11 loaded (device=${prefs.deviceName}, autoBackup=${prefs.autoBackupOnStart})")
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
        autoJob?.cancel()
        autoJob = null
        scope?.cancel()
        scope = null
        prefsRef = null
        engineRef = null
        Log.i(TAG, "Hesap.Ren unloaded")
    }

    companion object {
        private const val TAG = "HesapRen"
        private val ranThisSession = AtomicBoolean(false)
    }
}
