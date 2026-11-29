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
 * Injects a sleek, non-focusable single-row badge strip (`[⭐ 8.1 IMDb] [💚 %84 TMDB] [📅 2023] [⏱ 2s 18dk]`)
 * directly underneath the title block inside `result_data_holder` on both Phone/Tablet and TV.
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

    fun register(application: Application, initialActivity: Activity?) {
        registeredApp = application
        application.registerActivityLifecycleCallbacks(activityCallbacks)
        (initialActivity as? FragmentActivity)?.let { act ->
            attachToActivity(act)
            // Also scan any already-open ResultFragment immediately!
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
        if (!prefs.enabled) return

        monitorJob = scope.launch {
            // Stay alive while on this ResultFragment so late-loading titles & in-page recommendation clicks both update!
            while (isActive && fragment.isAdded) {
                if (prefs.enabled) {
                    tryResolveAndRender(fragment)
                }
                delay(600L)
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
        if (rawTitle.isEmpty()) return // Still loading

        // Already rendered for this exact title & still attached?
        val existing = root.findViewWithTag<View>(STRIP_TAG)
        if (rawTitle == resolvedForTitle && existing != null && existing.isAttachedToWindow) {
            return
        }

        val yearId = ctx.resources.getIdentifier("result_meta_year", "id", pkg)
        val yearHint = if (yearId != 0) root.findViewById<TextView>(yearId)?.text?.toString()?.trim() else null
        val isSeriesHint = detectIsSeries(root, pkg)

        resolvedForTitle = rawTitle
        val meta = engine.resolveMeta(rawTitle, yearHint, isSeriesHint) ?: return
        if (!meta.hasAnyData() || !fragment.isAdded) return

        val currentRoot = fragment.view as? ViewGroup ?: return
        val currentTitleView = currentRoot.findViewById<TextView>(titleId) ?: return
        renderStripBelowTitle(currentRoot, currentTitleView, meta)
    }

    private fun detectIsSeries(root: ViewGroup, pkg: String): Boolean? {
        val moviePlayId = root.context.resources.getIdentifier("result_play_movie", "id", pkg)
        val seriesSeasonId = root.context.resources.getIdentifier("result_season_button", "id", pkg)
        val tvSeriesId = root.context.resources.getIdentifier("result_play_series", "id", pkg)

        val tvSeriesView = if (tvSeriesId != 0) root.findViewById<View>(tvSeriesId) else null
        if (tvSeriesView != null && tvSeriesView.isShown) return true

        val seasonView = if (seriesSeasonId != 0) root.findViewById<View>(seriesSeasonId) else null
        if (seasonView != null && seasonView.isShown) return true

        val movieView = if (moviePlayId != 0) root.findViewById<View>(moviePlayId) else null
        if (movieView != null && movieView.isShown) return false

        return null
    }

    /**
     * Finds the vertical LinearLayout (`result_data_holder` or nearest vertical LinearLayout ancestor
     * of `titleView`) and returns `(container, insertionIndex)` right after the child holding `titleView`.
     */
    private fun findVerticalInsertTarget(root: ViewGroup, titleView: View): Pair<LinearLayout, Int>? {
        val ctx = root.context
        val dataHolderId = ctx.resources.getIdentifier("result_data_holder", "id", ctx.packageName)
        val dataHolder = if (dataHolderId != 0) root.findViewById<LinearLayout>(dataHolderId) else null

        if (dataHolder != null && dataHolder.orientation == LinearLayout.VERTICAL) {
            // Walk up from titleView until we hit a direct child of dataHolder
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

        // Fallback: walk up to nearest vertical LinearLayout ancestor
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
        if (!meta.year.isNullOrBlank()) {
            addBadge("📅 ${meta.year}", 0xDD1A2235.toInt(), 0xFF475569.toInt())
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
            }
        }
    }

    companion object {
        private const val STRIP_TAG = "superen_detayplus_strip"
    }
}
