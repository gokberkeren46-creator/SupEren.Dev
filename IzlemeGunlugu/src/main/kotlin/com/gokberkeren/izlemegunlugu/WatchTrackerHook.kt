package com.gokberkeren.izlemegunlugu

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import android.view.View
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
 * WatchTrackerHook (v2):
 * - Zero-loss millisecond accumulator (fixes ~30-35% undercounting on Android TV where integer
 *   `/ 1000L` truncation previously dropped 700-900ms per 2s tick).
 * - Triple playback verification: `currentPlayerStatus == IsPlaying` OR `player.getIsPlaying()`
 *   OR advancing media `player.getPosition()` (excluding seeks), so Android TV player status lags
 *   never drop watched minutes.
 * - Periodic cloud sync every 2.5 minutes during playback so turning off TV power mid-session
 *   never loses progress.
 */
class WatchTrackerHook(private val store: WatchLogStore) {

    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val registeredActivities = Collections.newSetFromMap(WeakHashMap<FragmentActivity, Boolean>())

    private var registeredApp: Application? = null
    private var currentActivityRef: WeakReference<FragmentActivity>? = null
    private var activePlayerRef: WeakReference<AbstractPlayerFragment<*>>? = null
    private var monitorJob: Job? = null

    @Volatile
    private var lastDetailPageTitle: String = ""

    private var pendingTitle: String = ""
    private var pendingEpisode: String = ""
    private var uncommittedPlayingMs: Long = 0L
    private var totalSessionMs: Long = 0L
    private var lastCloudPushElapsedMs: Long = 0L
    private var lastTickElapsedMs: Long = 0L
    private var lastVideoPosMs: Long = -1L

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
        scanExistingFragments(activity.supportFragmentManager)
    }

    private fun scanExistingFragments(fm: FragmentManager) {
        val list = try { fm.fragments } catch (_: Throwable) { return }
        for (f in list) {
            if (f == null || !f.isAdded) continue
            captureDetailTitleIfPresent(f)
            if (f is AbstractPlayerFragment<*> && f.isVisible) {
                startTrackingPlayer(f)
            }
            val childFm = try { f.childFragmentManager } catch (_: Throwable) { null }
            if (childFm != null) {
                scanExistingFragments(childFm)
            }
        }
    }

    private fun captureDetailTitleIfPresent(fragment: Fragment) {
        if (!fragment.javaClass.simpleName.startsWith("ResultFragment")) return
        mainScope.launch {
            repeat(10) {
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
        uncommittedPlayingMs = 0L
        totalSessionMs = 0L
        val now = SystemClock.elapsedRealtime()
        lastTickElapsedMs = now
        lastCloudPushElapsedMs = now
        lastVideoPosMs = readPlayerPositionSafe(fragment)

        monitorJob = mainScope.launch {
            while (isActive && fragment.isAdded) {
                delay(TICK_MS)
                val tickNow = SystemClock.elapsedRealtime()
                val wallDeltaMs = (tickNow - lastTickElapsedMs).coerceIn(0L, MAX_TICK_WALL_MS)
                lastTickElapsedMs = tickNow

                val resolvedMeta = extractPlayerTitleAndEpisode(fragment)
                if (resolvedMeta.first.isNotBlank()) {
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

                val curPosMs = readPlayerPositionSafe(fragment)
                val posDeltaMs = if (lastVideoPosMs >= 0L && curPosMs > lastVideoPosMs) {
                    curPosMs - lastVideoPosMs
                } else {
                    0L
                }
                if (curPosMs >= 0L) {
                    lastVideoPosMs = curPosMs
                }

                val statusPlaying = try {
                    fragment.currentPlayerStatus == CSPlayerLoading.IsPlaying
                } catch (_: Throwable) {
                    false
                }
                val playerFlagPlaying = try {
                    fragment.player.getIsPlaying()
                } catch (_: Throwable) {
                    false
                }
                val statusExplicitPaused = try {
                    fragment.currentPlayerStatus == CSPlayerLoading.IsPaused ||
                        fragment.currentPlayerStatus == CSPlayerLoading.IsBuffering
                } catch (_: Throwable) {
                    false
                }
                // Detect natural media progression (not a manual seek jump)
                val naturalPositionAdvance = posDeltaMs in 250L..(wallDeltaMs * 2 + 2_500L)
                val isGenuinelyPlaying = naturalPositionAdvance ||
                    (!statusExplicitPaused && (statusPlaying || playerFlagPlaying))

                if (isGenuinelyPlaying && wallDeltaMs > 0L) {
                    uncommittedPlayingMs += wallDeltaMs
                    totalSessionMs += wallDeltaMs

                    if (totalSessionMs >= MIN_RECORD_MS && uncommittedPlayingMs >= LOCAL_SAVE_INTERVAL_MS) {
                        val wholeSec = uncommittedPlayingMs / 1000L
                        uncommittedPlayingMs %= 1000L // Keep sub-second remainder!
                        if (wholeSec > 0L) {
                            val t = pendingTitle.ifBlank { lastDetailPageTitle }.ifBlank { "Bilinmeyen İçerik" }
                            val ep = pendingEpisode
                            val shouldPeriodicCloudPush = (tickNow - lastCloudPushElapsedMs) >= PERIODIC_CLOUD_PUSH_MS
                            if (shouldPeriodicCloudPush) {
                                lastCloudPushElapsedMs = tickNow
                            }
                            ioScope.launch {
                                store.addWatchedDelta(t, ep, wholeSec)
                                if (shouldPeriodicCloudPush) {
                                    store.pushMyDeviceToCloud()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun readPlayerPositionSafe(fragment: AbstractPlayerFragment<*>): Long {
        return try {
            (fragment.player.getPosition() ?: -1L)
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun flushSession(pushCloud: Boolean) {
        // Round nearest (>=500ms rounds up) on final session flush so not even 0.5s is lost
        val wholeSec = (uncommittedPlayingMs + 500L) / 1000L
        val totalMs = totalSessionMs
        val t = pendingTitle.ifBlank { lastDetailPageTitle }.ifBlank { "İçerik" }
        val ep = pendingEpisode
        uncommittedPlayingMs = 0L

        if (totalMs >= MIN_RECORD_MS && wholeSec > 0L && t.isNotBlank()) {
            ioScope.launch {
                store.addWatchedDelta(t, ep, wholeSec)
                if (pushCloud) {
                    store.pushMyDeviceToCloud()
                }
            }
        } else if (totalMs >= MIN_RECORD_MS && pushCloud) {
            ioScope.launch {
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
                val candidateIds = listOf(
                    "player_video_title",
                    "player_video_title_rez",
                    "exo_title",
                    "video_title"
                )
                for (idName in candidateIds) {
                    val viewId = ctx.resources.getIdentifier(idName, "id", pkg)
                    if (viewId == 0) continue
                    val raw = root.findViewById<TextView>(viewId)?.text?.toString()?.trim().orEmpty()
                    if (raw.isBlank()) continue

                    val epMatch = EPISODE_REGEX.find(raw)
                    if (epMatch != null && epLabel.isBlank()) {
                        epLabel = epMatch.value.trim()
                    }
                    if (title.isBlank()) {
                        val stripped = raw.replace(EPISODE_REGEX, "").trim().trim('-', ':', '•', '|')
                        if (stripped.length >= 2) {
                            title = stripped
                        } else if (idName == "player_video_title") {
                            title = raw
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
        override fun onActivityPaused(activity: Activity) {
            if (currentActivityRef?.get() === activity && activePlayerRef?.get() != null) {
                flushSession(pushCloud = true)
            }
        }
        override fun onActivityStopped(activity: Activity) {
            if (currentActivityRef?.get() === activity && activePlayerRef?.get() != null) {
                flushSession(pushCloud = true)
            }
        }
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            (activity as? FragmentActivity)?.let { registeredActivities.remove(it) }
            if (currentActivityRef?.get() === activity) currentActivityRef = null
        }
    }

    private val fragmentCallbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
            captureDetailTitleIfPresent(f)
            if (f is AbstractPlayerFragment<*>) {
                startTrackingPlayer(f)
            }
        }
        override fun onFragmentStarted(fm: FragmentManager, f: Fragment) {
            captureDetailTitleIfPresent(f)
            if (f is AbstractPlayerFragment<*>) {
                startTrackingPlayer(f)
            }
        }
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
            captureDetailTitleIfPresent(f)
            if (f is AbstractPlayerFragment<*>) {
                startTrackingPlayer(f)
            }
        }
        override fun onFragmentPaused(fm: FragmentManager, f: Fragment) {
            if (f is AbstractPlayerFragment<*> && activePlayerRef?.get() === f) {
                flushSession(pushCloud = true)
            }
        }
        override fun onFragmentStopped(fm: FragmentManager, f: Fragment) {
            if (f is AbstractPlayerFragment<*> && activePlayerRef?.get() === f) {
                monitorJob?.cancel()
                monitorJob = null
                flushSession(pushCloud = true)
                activePlayerRef = null
            }
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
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
        private const val MAX_TICK_WALL_MS = 15_000L
        private const val MIN_RECORD_MS = 15_000L
        private const val LOCAL_SAVE_INTERVAL_MS = 15_000L
        private const val PERIODIC_CLOUD_PUSH_MS = 150_000L // 2.5 min
        private val EPISODE_REGEX = Regex("""(?i)(S\d+\s*[EB:]\s*\d+|\d+\.\s*Sezon\s*\d+\.\s*Bölüm|Bölüm\s*\d+|Episode\s*\d+)""")
    }
}
