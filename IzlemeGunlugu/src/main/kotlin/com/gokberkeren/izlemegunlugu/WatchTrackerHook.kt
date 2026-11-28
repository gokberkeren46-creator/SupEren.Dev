package com.gokberkeren.izlemegunlugu

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import com.lagradost.cloudstream3.ui.player.AbstractPlayerFragment
import com.lagradost.cloudstream3.ui.player.CSPlayerLoading
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/**
 * Passively tracks genuine playback duration (`CSPlayerLoading.IsPlaying` only)
 * across movies and series episodes, flushing to local storage & cloud sync without UI lag.
 */
class WatchTrackerHook(private val store: WatchLogStore) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val registeredActivities = Collections.newSetFromMap(WeakHashMap<FragmentActivity, Boolean>())

    private var registeredApp: Application? = null
    private var currentActivityRef: WeakReference<FragmentActivity>? = null
    private var activePlayerRef: WeakReference<AbstractPlayerFragment<*>>? = null
    private var monitorJob: Job? = null

    @Volatile
    private var lastDetailPageTitle: String = ""

    private var pendingTitle: String = ""
    private var pendingEpisode: String = ""
    private var uncommitedSeconds: Long = 0L
    private var totalSessionSeconds: Long = 0L
    private var lastTickElapsedMs: Long = 0L

    fun register(application: Application, initialActivity: Activity?) {
        registeredApp = application
        application.registerActivityLifecycleCallbacks(activityCallbacks)
        (initialActivity as? FragmentActivity)?.let { attachToActivity(it) }
    }

    fun unregister() {
        flushSession(pushCloud = false)
        monitorJob?.cancel()
        monitorJob = null
        registeredApp?.let {
            try { it.unregisterActivityLifecycleCallbacks(activityCallbacks) } catch (_: Throwable) {}
        }
        registeredApp = null
        for (act in registeredActivities.toList()) {
            try { act.supportFragmentManager.unregisterFragmentLifecycleCallbacks(fragmentCallbacks) } catch (_: Throwable) {}
        }
        registeredActivities.clear()
        activePlayerRef = null
    }

    fun currentActivity(): FragmentActivity? = currentActivityRef?.get()?.takeIf {
        !it.isFinishing && !it.isDestroyed
    }

    private fun attachToActivity(activity: FragmentActivity) {
        currentActivityRef = WeakReference(activity)
        if (registeredActivities.add(activity)) {
            activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragmentCallbacks, true)
        }
    }

    private fun captureDetailTitleIfPresent(fragment: Fragment) {
        if (!fragment.javaClass.simpleName.startsWith("ResultFragment")) return
        scope.launch {
            repeat(8) {
                if (!fragment.isAdded) return@launch
                val root = fragment.view as? ViewGroup
                if (root != null) {
                    val ctx = root.context
                    val titleId = ctx.resources.getIdentifier("result_title", "id", ctx.packageName)
                    if (titleId != 0) {
                        val text = root.findViewById<TextView>(titleId)?.text?.toString()?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            lastDetailPageTitle = text
                            return@launch
                        }
                    }
                }
                delay(500L)
            }
        }
    }

    private fun startTrackingPlayer(fragment: AbstractPlayerFragment<*>) {
        if (activePlayerRef?.get() === fragment && monitorJob?.isActive == true) return
        flushSession(pushCloud = false)

        activePlayerRef = WeakReference(fragment)
        pendingTitle = lastDetailPageTitle
        pendingEpisode = ""
        uncommitedSeconds = 0L
        totalSessionSeconds = 0L
        lastTickElapsedMs = SystemClock.elapsedRealtime()

        monitorJob = scope.launch {
            while (isActive && fragment.isAdded) {
                delay(TICK_MS)
                val now = SystemClock.elapsedRealtime()
                val elapsedSec = ((now - lastTickElapsedMs) / 1000L).coerceIn(1L, 6L)
                lastTickElapsedMs = now

                val resolvedMeta = extractPlayerTitleAndEpisode(fragment)
                if (resolvedMeta.first.isNotBlank()) {
                    // If episode switched inside the player, flush previous episode first!
                    if (pendingTitle.isNotBlank() &&
                        (resolvedMeta.first != pendingTitle ||
                            (resolvedMeta.second.isNotBlank() && pendingEpisode.isNotBlank() && resolvedMeta.second != pendingEpisode))
                    ) {
                        flushSession(pushCloud = true)
                    }
                    pendingTitle = resolvedMeta.first
                }
                if (resolvedMeta.second.isNotBlank()) {
                    pendingEpisode = resolvedMeta.second
                }

                val isPlaying = try {
                    fragment.currentPlayerStatus == CSPlayerLoading.IsPlaying
                } catch (_: Throwable) {
                    false
                }

                if (isPlaying) {
                    uncommitedSeconds += elapsedSec
                    totalSessionSeconds += elapsedSec
                    // Persist locally every 20s of real playback once session >= 15s
                    if (totalSessionSeconds >= MIN_RECORD_SEC && uncommitedSeconds >= 20L) {
                        val delta = uncommitedSeconds
                        uncommitedSeconds = 0L
                        val t = pendingTitle.ifBlank { "Bilinmeyen İçerik" }
                        val ep = pendingEpisode
                        scope.launch {
                            store.addWatchedDelta(t, ep, delta)
                        }
                    }
                }
            }
        }
    }

    private fun flushSession(pushCloud: Boolean) {
        val delta = uncommitedSeconds
        val total = totalSessionSeconds
        val t = pendingTitle.ifBlank { lastDetailPageTitle }.ifBlank { "İçerik" }
        val ep = pendingEpisode
        uncommitedSeconds = 0L

        if (total >= MIN_RECORD_SEC && delta > 0L && t.isNotBlank()) {
            scope.launch {
                store.addWatchedDelta(t, ep, delta)
                if (pushCloud) {
                    store.pushMyDeviceToCloud()
                }
            }
        } else if (total >= MIN_RECORD_SEC && pushCloud) {
            scope.launch {
                store.pushMyDeviceToCloud()
            }
        }
    }

    private fun extractPlayerTitleAndEpisode(fragment: AbstractPlayerFragment<*>): Pair<String, String> {
        var title = lastDetailPageTitle
        var epLabel = ""
        try {
            val root = fragment.view as? ViewGroup
            if (root != null) {
                val ctx = root.context
                val pkg = ctx.packageName
                // Check player's header title TextViews (`player_video_title`, `player_video_title_rez`)
                val mainTitleId = ctx.resources.getIdentifier("player_video_title", "id", pkg)
                if (mainTitleId != 0) {
                    val raw = root.findViewById<TextView>(mainTitleId)?.text?.toString()?.trim().orEmpty()
                    if (raw.isNotBlank()) {
                        val epMatch = EPISODE_REGEX.find(raw)
                        if (epMatch != null) {
                            epLabel = epMatch.value.trim()
                        }
                        if (title.isBlank()) {
                            title = raw.replace(EPISODE_REGEX, "").trim().trim('-', ':', '•').ifBlank { raw }
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return title to epLabel
    }

    private val activityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            (activity as? FragmentActivity)?.let { attachToActivity(it) }
        }
        override fun onActivityStarted(activity: Activity) {
            (activity as? FragmentActivity)?.let { attachToActivity(it) }
        }
        override fun onActivityResumed(activity: Activity) {
            (activity as? FragmentActivity)?.let { attachToActivity(it) }
        }
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            if (currentActivityRef?.get() === activity) currentActivityRef = null
        }
    }

    private val fragmentCallbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
            captureDetailTitleIfPresent(f)
            if (f is AbstractPlayerFragment<*>) {
                startTrackingPlayer(f)
            }
        }
        override fun onFragmentPaused(fm: FragmentManager, f: Fragment) {
            if (f is AbstractPlayerFragment<*> && activePlayerRef?.get() === f) {
                monitorJob?.cancel()
                monitorJob = null
                flushSession(pushCloud = true)
                activePlayerRef = null
            }
        }
    }

    companion object {
        private const val TICK_MS = 2_000L
        private const val MIN_RECORD_SEC = 15L
        private val EPISODE_REGEX = Regex("""(?i)(S\d+\s*[EB:]\s*\d+|\d+\.\s*Sezon\s*\d+\.\s*Bölüm|Bölüm\s*\d+|Episode\s*\d+)""")
    }
}
