package com.gokberkeren.detayplus

import android.app.Activity
import android.app.Application
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap

/**
 * DetayPlus (v3):
 *  - Injects a non-focusable single-row badge strip (`[⭐ 8.1 IMDb] [💚 %84 TMDB] [📅 16 Tem 2010] [⏱ 2s 18dk]`)
 *    directly underneath the title block inside `result_data_holder` on both Phone/Tablet and TV.
 *  - For TV Series: fetches exact per-episode air dates for the displayed season (1 TMDB call per season,
 *    cached) and displays them inside `episode_date` (large cards) or alongside `episode_text` (compact cards).
 */
class ResultBadgeStripHook(
    private val prefs: DetayPrefs,
    private val engine: DetayMetaEngine
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val registeredActivities = Collections.newSetFromMap(WeakHashMap<FragmentActivity, Boolean>())

    private var registeredApp: Application? = null
    private var currentActivityRef: WeakReference<FragmentActivity>? = null
    private var activeFragmentRef: WeakReference<Fragment>? = null
    private var stripRef: WeakReference<View>? = null
    private var monitorJob: Job? = null
    private var resolvedForTitle: String = ""
    private var resolvedMeta: RichDetailMeta? = null

    fun register(application: Application, initialActivity: Activity?) {
        registeredApp = application
        application.registerActivityLifecycleCallbacks(activityCallbacks)
        (initialActivity as? FragmentActivity)?.let { act ->
            attachToActivity(act)
            scanExistingResultFragment(act.supportFragmentManager)?.let { f ->
                startWatchingResultPage(f)
            }
        }
    }

    fun unregister() {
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
        removeStrip()
    }

    fun currentActivity(): FragmentActivity? = currentActivityRef?.get()?.takeIf {
        !it.isFinishing && !it.isDestroyed
    }

    fun refreshStyle() {
        removeStrip()
        resolvedForTitle = ""
        resolvedMeta = null
        val frag = activeFragmentRef?.get()
        if (frag != null && prefs.enabled) {
            startWatchingResultPage(frag)
        }
    }

    private fun attachToActivity(activity: FragmentActivity) {
        currentActivityRef = WeakReference(activity)
        if (registeredActivities.add(activity)) {
            activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragmentCallbacks, true)
        }
    }

    private fun isResultFragment(f: Fragment): Boolean {
        if (f.javaClass.simpleName.startsWith("ResultFragment")) return true
        val v = f.view ?: return false
        val ctx = v.context ?: return false
        val titleId = ctx.resources.getIdentifier("result_title", "id", ctx.packageName)
        return titleId != 0 && v.findViewById<View>(titleId) != null
    }

    private fun scanExistingResultFragment(fm: FragmentManager): Fragment? {
        val list = try { fm.fragments } catch (_: Throwable) { return null }
        for (f in list) {
            if (f == null || !f.isAdded) continue
            if (isResultFragment(f)) return f
            val childFm = try { f.childFragmentManager } catch (_: Throwable) { null }
            if (childFm != null) {
                val nested = scanExistingResultFragment(childFm)
                if (nested != null) return nested
            }
        }
        return null
    }

    private fun startWatchingResultPage(fragment: Fragment) {
        monitorJob?.cancel()
        activeFragmentRef = WeakReference(fragment)
        resolvedForTitle = ""
        resolvedMeta = null
        if (!prefs.enabled) return

        monitorJob = scope.launch {
            while (isActive && fragment.isAdded) {
                if (prefs.enabled) {
                    tryResolveAndRender(fragment)
                    val meta = resolvedMeta
                    if (meta != null && meta.isSeries && meta.tmdbId > 0) {
                        decorateVisibleEpisodeCards(fragment, meta.tmdbId)
                    }
                }
                delay(650L)
            }
        }
    }

    private suspend fun tryResolveAndRender(fragment: Fragment) {
        val root = fragment.view as? ViewGroup ?: return
        val ctx = root.context
        val pkg = ctx.packageName

        val titleId = ctx.resources.getIdentifier("result_title", "id", pkg)
        if (titleId == 0) return
        val titleView = root.findViewById<TextView>(titleId) ?: return
        val rawTitle = titleView.text?.toString()?.trim().orEmpty()
        if (rawTitle.isEmpty()) return

        val existing = root.findViewWithTag<View>(STRIP_TAG)
        if (rawTitle == resolvedForTitle && existing != null && existing.isAttachedToWindow) {
            return
        }

        val yearId = ctx.resources.getIdentifier("result_meta_year", "id", pkg)
        val yearHint = if (yearId != 0) root.findViewById<TextView>(yearId)?.text?.toString()?.trim() else null
        val isSeriesHint = detectIsSeries(root, pkg)

        resolvedForTitle = rawTitle
        val meta = engine.resolveMeta(rawTitle, yearHint, isSeriesHint)
        resolvedMeta = meta
        if (meta == null || !meta.hasAnyData() || !fragment.isAdded) return

        val currentRoot = fragment.view as? ViewGroup ?: return
        val currentTitleView = currentRoot.findViewById<TextView>(titleId) ?: return
        renderStripBelowTitle(currentRoot, currentTitleView, meta)
    }

    private suspend fun decorateVisibleEpisodeCards(fragment: Fragment, tmdbId: Int) {
        val root = fragment.view as? ViewGroup ?: return
        val ctx = root.context
        val pkg = ctx.packageName

        val rvId = ctx.resources.getIdentifier("result_episodes", "id", pkg)
        if (rvId == 0) return
        val rv = root.findViewById<ViewGroup>(rvId) ?: return
        if (rv.childCount == 0 || !rv.isShown) return

        val adapterItems = readAdapterEpisodes(rv)
        val epDateId = ctx.resources.getIdentifier("episode_date", "id", pkg)
        val epTextId = ctx.resources.getIdentifier("episode_text", "id", pkg)

        // Discover which seasons are currently visible in the RecyclerView
        val visiblePairs = ArrayList<Triple<View, Int, Int>>() // (childView, season, episode)
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            val pos = getChildAdapterPosition(rv, child)
            val epObj = if (pos >= 0 && pos < adapterItems.size) adapterItems[pos] else null
            val season = epObj?.season ?: 1
            val epNum = epObj?.episode ?: parseEpisodeNumberFallback(child, epTextId)
            if (epNum != null && epNum > 0) {
                visiblePairs.add(Triple(child, season, epNum))
            }
        }
        if (visiblePairs.isEmpty()) return

        val distinctSeasons = visiblePairs.map { it.second }.distinct()
        val seasonMaps = HashMap<Int, Map<Int, String>>()
        for (s in distinctSeasons) {
            seasonMaps[s] = engine.fetchSeasonAirDates(tmdbId, s)
        }

        if (!fragment.isAdded) return

        for ((child, season, epNum) in visiblePairs) {
            val airDate = seasonMaps[season]?.get(epNum) ?: continue
            val epDateView = if (epDateId != 0) child.findViewById<TextView>(epDateId) else null
            if (epDateView != null) {
                if (epDateView.text?.toString() != airDate || epDateView.visibility != View.VISIBLE) {
                    epDateView.text = airDate
                    epDateView.visibility = View.VISIBLE
                }
            } else if (epTextId != 0) {
                val epTextView = child.findViewById<TextView>(epTextId) ?: continue
                val cur = epTextView.text?.toString().orEmpty()
                if (cur.isNotBlank() && !cur.contains(airDate)) {
                    // Strip any previously appended date from recycled ViewHolder before appending new date
                    val base = cur.substringBefore(DATE_SEP)
                    epTextView.text = "$base$DATE_SEP$airDate"
                }
            }
        }
    }

    private fun readAdapterEpisodes(rv: ViewGroup): List<ResultEpisode> {
        return try {
            val adapter = rv.javaClass.getMethod("getAdapter").invoke(rv) ?: return emptyList()
            val getListMethod = adapter.javaClass.methods.firstOrNull {
                (it.name == "getCurrentList" || it.name == "getCardList") && it.parameterTypes.isEmpty()
            }
            val list = getListMethod?.invoke(adapter) as? List<*> ?: return emptyList()
            list.filterIsInstance<ResultEpisode>()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun getChildAdapterPosition(rv: ViewGroup, child: View): Int {
        return try {
            val m = rv.javaClass.getMethod("getChildAdapterPosition", View::class.java)
            (m.invoke(rv, child) as? Int) ?: -1
        } catch (_: Throwable) {
            -1
        }
    }

    private fun parseEpisodeNumberFallback(child: View, epTextId: Int): Int? {
        if (epTextId == 0) return null
        val txt = child.findViewById<TextView>(epTextId)?.text?.toString() ?: return null
        val m = Regex("""(\d+)""").find(txt) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    private fun detectIsSeries(root: ViewGroup, pkg: String): Boolean? {
        val moviePlayId = root.context.resources.getIdentifier("result_play_movie", "id", pkg)
        val seriesSeasonId = root.context.resources.getIdentifier("result_season_button", "id", pkg)
        val tvSeriesId = root.context.resources.getIdentifier("result_play_series", "id", pkg)
        val rvId = root.context.resources.getIdentifier("result_episodes", "id", pkg)

        val tvSeriesView = if (tvSeriesId != 0) root.findViewById<View>(tvSeriesId) else null
        if (tvSeriesView != null && tvSeriesView.isShown) return true

        val seasonView = if (seriesSeasonId != 0) root.findViewById<View>(seriesSeasonId) else null
        if (seasonView != null && seasonView.isShown) return true

        val rvView = if (rvId != 0) root.findViewById<ViewGroup>(rvId) else null
        if (rvView != null && rvView.isShown && rvView.childCount > 0) return true

        val movieView = if (moviePlayId != 0) root.findViewById<View>(moviePlayId) else null
        if (movieView != null && movieView.isShown) return false

        return null
    }

    private fun findVerticalInsertTarget(root: ViewGroup, titleView: View): Pair<LinearLayout, Int>? {
        val ctx = root.context
        val dataHolderId = ctx.resources.getIdentifier("result_data_holder", "id", ctx.packageName)
        val dataHolder = if (dataHolderId != 0) root.findViewById<LinearLayout>(dataHolderId) else null

        if (dataHolder != null && dataHolder.orientation == LinearLayout.VERTICAL) {
            var cur: View? = titleView
            while (cur != null && cur.parent !== dataHolder) {
                cur = cur.parent as? View
            }
            if (cur != null) {
                val idx = (dataHolder.indexOfChild(cur) + 1).coerceIn(0, dataHolder.childCount)
                return dataHolder to idx
            }
            return dataHolder to 0
        }

        var child: View = titleView
        var p = titleView.parent
        while (p is ViewGroup) {
            if (p is LinearLayout && p.orientation == LinearLayout.VERTICAL) {
                val idx = (p.indexOfChild(child) + 1).coerceIn(0, p.childCount)
                return p to idx
            }
            child = p
            p = p.parent
        }
        return null
    }

    private fun renderStripBelowTitle(root: ViewGroup, titleView: TextView, meta: RichDetailMeta) {
        root.findViewWithTag<View>(STRIP_TAG)?.let { old ->
            (old.parent as? ViewGroup)?.removeView(old)
        }

        val (targetContainer, insertIdx) = findVerticalInsertTarget(root, titleView) ?: return
        val ctx = root.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()

        val compact = prefs.compactMode
        val textSp = if (compact) 10.5f else 11.8f
        val padH = if (compact) dp(8) else dp(10)
        val padV = if (compact) dp(3) else dp(4)

        val scrollWrapper = HorizontalScrollView(ctx).apply {
            tag = STRIP_TAG
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            isClickable = false
        }

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = false
            isClickable = false
        }

        fun addBadge(label: String, bgColor: Int, strokeColor: Int) {
            val pill = TextView(ctx).apply {
                text = label
                textSize = textSp
                setTextColor(Color.WHITE)
                setTypeface(typeface, Typeface.BOLD)
                setSingleLine(true)
                isFocusable = false
                isClickable = false
                setPadding(padH, padV, padH, padV)
                background = GradientDrawable().apply {
                    setColor(bgColor)
                    cornerRadius = dp(7).toFloat()
                    setStroke(dp(1), strokeColor)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(6)
                }
            }
            row.addView(pill)
        }

        if (meta.imdbScore != null) {
            val s = String.format(Locale.US, "⭐ %.1f IMDb", meta.imdbScore)
            addBadge(s, 0xDD271F0B.toInt(), 0xFFF59E0B.toInt())
        }
        if (meta.tmdbPercent != null) {
            addBadge("💚 %${meta.tmdbPercent} TMDB", 0xDD063729.toInt(), 0xFF10B981.toInt())
        }
        if (!meta.releaseDateLabel.isNullOrBlank()) {
            addBadge("📅 ${meta.releaseDateLabel}", 0xDD1A2235.toInt(), 0xFF475569.toInt())
        }
        if (!meta.durationLabel.isNullOrBlank()) {
            val icon = if (meta.durationLabel.contains("Sezon")) "📺" else "⏱"
            addBadge("$icon ${meta.durationLabel}", 0xDD1B1E38.toInt(), 0xFF6366F1.toInt())
        }

        if (row.childCount == 0) return

        scrollWrapper.addView(row)
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(5)
            bottomMargin = dp(5)
        }

        targetContainer.addView(scrollWrapper, insertIdx.coerceIn(0, targetContainer.childCount), lp)
        stripRef = WeakReference(scrollWrapper)
    }

    private fun removeStrip() {
        val v = stripRef?.get() ?: return
        (v.parent as? ViewGroup)?.let {
            try { it.removeView(v) } catch (_: Throwable) {}
        }
        stripRef = null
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
            if (isResultFragment(f)) {
                startWatchingResultPage(f)
            }
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            if (activeFragmentRef?.get() === f) {
                monitorJob?.cancel()
                stripRef = null
                activeFragmentRef = null
                resolvedForTitle = ""
                resolvedMeta = null
            }
        }
    }

    companion object {
        private const val STRIP_TAG = "superen_detayplus_strip"
        private const val DATE_SEP = " • "
    }
}
