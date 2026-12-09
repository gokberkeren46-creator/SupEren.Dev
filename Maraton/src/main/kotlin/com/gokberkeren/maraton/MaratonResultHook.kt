package com.gokberkeren.maraton

import android.app.Activity
import android.app.Application
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
import java.util.WeakHashMap

class MaratonResultHook(
    private val prefs: MaratonPrefs,
    private val resolver: MaratonRuntimeResolver
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val registeredActivities = Collections.newSetFromMap(WeakHashMap<FragmentActivity, Boolean>())

    private var registeredApp: Application? = null
    private var currentActivityRef: WeakReference<FragmentActivity>? = null
    private var activeFragmentRef: WeakReference<Fragment>? = null
    private var pillRef: WeakReference<View>? = null
    private var monitorJob: Job? = null

    private var lastTitle: String = ""
    private var lastTmdbRuntime: TmdbSeriesRuntime? = null
    private var lastSignature: String = ""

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
        removePill()
    }

    fun currentActivity(): FragmentActivity? = currentActivityRef?.get()?.takeIf {
        !it.isFinishing && !it.isDestroyed
    }

    fun refresh() {
        lastSignature = ""
        removePill()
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
        lastTitle = ""
        lastTmdbRuntime = null
        lastSignature = ""
        if (!prefs.enabled) return

        monitorJob = scope.launch {
            while (isActive && fragment.isAdded) {
                if (prefs.enabled) {
                    tryRenderPill(fragment)
                } else {
                    removePill()
                }
                delay(800L)
            }
        }
    }

    private suspend fun tryRenderPill(fragment: Fragment) {
        val root = fragment.view as? ViewGroup ?: return
        val ctx = root.context
        val pkg = ctx.packageName

        val rvId = ctx.resources.getIdentifier("result_episodes", "id", pkg)
        if (rvId == 0) return
        val rv = root.findViewById<ViewGroup>(rvId) ?: return
        val seasonEpisodes = readAdapterEpisodes(rv)
        if (seasonEpisodes.isEmpty()) {
            // Movie or episodes not yet loaded
            removePill()
            return
        }

        val titleId = ctx.resources.getIdentifier("result_title", "id", pkg)
        val titleView = if (titleId != 0) root.findViewById<TextView>(titleId) else null
        val rawTitle = titleView?.text?.toString()?.trim().orEmpty()
        if (rawTitle.isEmpty()) return

        if (rawTitle != lastTitle) {
            lastTitle = rawTitle
            lastTmdbRuntime = resolver.resolveSeriesRuntime(rawTitle)
        }
        if (!fragment.isAdded) return

        val allSeriesEpisodes = readAllSeriesEpisodesFromFragment(fragment).ifEmpty { seasonEpisodes }
        val activeList = if (prefs.defaultScopeAllSeries && allSeriesEpisodes.size >= seasonEpisodes.size) {
            allSeriesEpisodes
        } else {
            seasonEpisodes
        }

        val seasonInfos = MaratonCalculator.extractEpisodeInfo(
            seasonEpisodes,
            lastTmdbRuntime?.avgEpisodeMinutes,
            prefs.fallbackEpisodeMinutes
        )
        val allInfos = if (allSeriesEpisodes === seasonEpisodes) {
            seasonInfos
        } else {
            MaratonCalculator.extractEpisodeInfo(
                allSeriesEpisodes,
                lastTmdbRuntime?.avgEpisodeMinutes,
                prefs.fallbackEpisodeMinutes
            )
        }

        val shownInfos = if (prefs.defaultScopeAllSeries && allInfos.size >= seasonInfos.size) allInfos else seasonInfos
        val stats = MaratonCalculator.calculate(shownInfos, prefs.dailyEpisodes, prefs.playbackSpeed)

        val sig = "$rawTitle:${shownInfos.size}:${stats.remainingEpisodes}:${stats.effectiveRemainingMinutes}:${prefs.dailyEpisodes}:${prefs.playbackSpeed}:${prefs.defaultScopeAllSeries}"
        val existing = root.findViewWithTag<View>(PILL_TAG)
        if (sig == lastSignature && existing != null && existing.isAttachedToWindow) {
            return
        }
        lastSignature = sig

        val currentRoot = fragment.view as? ViewGroup ?: return
        val currentTitleView = if (titleId != 0) currentRoot.findViewById<TextView>(titleId) else null
        if (currentTitleView == null) return

        renderPillBelowTitle(
            root = currentRoot,
            titleView = currentTitleView,
            seriesTitle = rawTitle,
            stats = stats,
            seasonInfos = seasonInfos,
            allInfos = allInfos
        )
    }

    private fun renderPillBelowTitle(
        root: ViewGroup,
        titleView: TextView,
        seriesTitle: String,
        stats: MarathonStats,
        seasonInfos: List<MarathonEpisodeInfo>,
        allInfos: List<MarathonEpisodeInfo>
    ) {
        val ctx = root.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val parent = titleView.parent as? ViewGroup ?: return
        val existing = parent.findViewWithTag<View>(PILL_TAG)
        if (existing != null) {
            parent.removeView(existing)
        }

        val pill = LinearLayout(ctx).apply {
            tag = PILL_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = createPillBackground(d)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(4)
            }
        }

        val labelText = if (stats.remainingEpisodes <= 0) {
            "🏁 Tüm bölümler tamamlandı • Planlayıcı ›"
        } else {
            val durStr = MaratonCalculator.formatDuration(stats.effectiveRemainingMinutes)
            "🏁 Kalan ${stats.remainingEpisodes} bölüm ≈ $durStr • Planla ›"
        }

        val tv = TextView(ctx).apply {
            text = labelText
            textSize = 12.5f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(ColorStateList.valueOf(Color.parseColor("#E6F4FF")))
            maxLines = 1
        }
        pill.addView(tv)

        pill.setOnClickListener {
            val act = currentActivity() ?: (ctx as? Activity) ?: return@setOnClickListener
            MaratonPlannerDialog.show(
                activity = act,
                seriesTitle = seriesTitle,
                seasonEpisodes = seasonInfos,
                allEpisodes = allInfos,
                prefs = prefs,
                onPrefsChanged = {
                    lastSignature = ""
                }
            )
        }

        // Insert right after DetayPlus strip if present, otherwise right after titleView
        var insertIdx = parent.indexOfChild(titleView) + 1
        if (insertIdx < parent.childCount) {
            val nextTag = parent.getChildAt(insertIdx)?.tag?.toString().orEmpty()
            if (nextTag.contains("detay", ignoreCase = true) || nextTag.contains("badge", ignoreCase = true)) {
                insertIdx++
            }
        }
        parent.addView(pill, insertIdx.coerceAtMost(parent.childCount))
        pillRef = WeakReference(pill)
    }

    private fun createPillBackground(density: Float): StateListDrawable {
        val radius = 20f * density
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.parseColor("#CC142233"))
            setStroke((1.2f * density).toInt(), Color.parseColor("#6638BDF8"))
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.parseColor("#E61E3A5F"))
            setStroke((2.2f * density).toInt(), Color.parseColor("#FF38BDF8"))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun removePill() {
        val p = pillRef?.get()
        if (p != null) {
            (p.parent as? ViewGroup)?.removeView(p)
        }
        pillRef = null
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

    private fun readAllSeriesEpisodesFromFragment(fragment: Fragment): List<ResultEpisode> {
        return try {
            var cls: Class<*>? = fragment.javaClass
            var vm: Any? = null
            while (cls != null && vm == null) {
                for (f in cls.declaredFields) {
                    if (f.name.contains("viewModel", ignoreCase = true)) {
                        f.isAccessible = true
                        val value = f.get(fragment)
                        if (value != null && value.javaClass.simpleName.contains("ResultViewModel")) {
                            vm = value
                            break
                        }
                    }
                }
                cls = cls.superclass
            }
            if (vm == null) return emptyList()

            // Try to find any field or LiveData holding List<ResultEpisode> or Map<*, List<ResultEpisode>>
            var vmCls: Class<*>? = vm.javaClass
            val collected = ArrayList<ResultEpisode>()
            while (vmCls != null) {
                for (f in vmCls.declaredFields) {
                    if (f.name.contains("episode", ignoreCase = true) || f.name.contains("dub", ignoreCase = true)) {
                        f.isAccessible = true
                        val raw = try { f.get(vm) } catch (_: Throwable) { null } ?: continue
                        val unwrapped = try {
                            raw.javaClass.getMethod("getValue").invoke(raw)
                        } catch (_: Throwable) {
                            raw
                        }
                        when (unwrapped) {
                            is List<*> -> {
                                val eps = unwrapped.filterIsInstance<ResultEpisode>()
                                if (eps.size > collected.size) {
                                    collected.clear()
                                    collected.addAll(eps)
                                }
                            }
                            is Map<*, *> -> {
                                val flat = unwrapped.values.flatMap { v ->
                                    (v as? List<*>)?.filterIsInstance<ResultEpisode>().orEmpty()
                                }
                                if (flat.size > collected.size) {
                                    collected.clear()
                                    collected.addAll(flat)
                                }
                            }
                        }
                    }
                }
                vmCls = vmCls.superclass
            }
            collected.distinctBy { it.id }
        } catch (_: Throwable) {
            emptyList()
        }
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
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {
            (activity as? FragmentActivity)?.let { registeredActivities.remove(it) }
        }
    }

    private val fragmentCallbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
            if (isResultFragment(f)) {
                startWatchingResultPage(f)
            }
        }
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
            if (isResultFragment(f) && activeFragmentRef?.get() !== f) {
                startWatchingResultPage(f)
            }
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            if (activeFragmentRef?.get() === f) {
                monitorJob?.cancel()
                monitorJob = null
                removePill()
            }
        }
    }

    companion object {
        private const val PILL_TAG = "maraton_summary_pill_v1"
    }
}
