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
        scanExistingResultFragment(activity.supportFragmentManager)?.let { f ->
            if (activeFragmentRef?.get() !== f || monitorJob?.isActive != true) {
                startWatchingResultPage(f)
            }
        }
    }

    private fun isResultFragment(f: Fragment): Boolean {
        val name = f.javaClass.simpleName
        if (name.startsWith("ResultFragment")) return true
        val v = f.view ?: return false
        val ctx = v.context ?: return false
        val titleId = ctx.resources.getIdentifier("result_title", "id", ctx.packageName)
        return titleId != 0 && v.findViewById<View>(titleId) != null
    }

    private fun scanExistingResultFragment(fm: FragmentManager): Fragment? {
        val list = try { fm.fragments } catch (_: Throwable) { return null }
        for (f in list.asReversed()) {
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
        if (activeFragmentRef?.get() === fragment && monitorJob?.isActive == true) return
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
                delay(650L)
            }
        }
    }

    private suspend fun tryRenderPill(fragment: Fragment) {
        val root = fragment.view as? ViewGroup ?: return
        val ctx = root.context ?: return
        val pkg = ctx.packageName

        val titleId = ctx.resources.getIdentifier("result_title", "id", pkg)
        if (titleId == 0) return
        val titleView = root.findViewById<TextView>(titleId) ?: return
        val rawTitle = titleView.text?.toString()?.trim().orEmpty()
        if (rawTitle.isEmpty()) return

        // Deeply collect visible season episodes + all series episodes
        val seasonEpisodes = collectEpisodesFromViews(root, pkg)
        val vmEpisodes = collectAllEpisodesFromViewModel(fragment)
        val effectiveSeasonEps = seasonEpisodes.ifEmpty { vmEpisodes }
        val effectiveAllEps = if (vmEpisodes.size > effectiveSeasonEps.size) vmEpisodes else effectiveSeasonEps

        val isSeriesUI = detectIsSeriesUi(root, pkg)
        if (effectiveSeasonEps.isEmpty() && isSeriesUI == false) {
            // Confirmed Movie
            removePill()
            return
        }
        if (effectiveSeasonEps.isEmpty() && isSeriesUI != true) {
            // Still loading detail page; wait until UI decides movie vs series
            return
        }

        if (rawTitle != lastTitle) {
            lastTitle = rawTitle
            lastTmdbRuntime = resolver.resolveSeriesRuntime(rawTitle)
        }
        if (!fragment.isAdded) return

        val avgRuntime = lastTmdbRuntime?.avgEpisodeMinutes
        val seasonInfos: List<MarathonEpisodeInfo>
        val allInfos: List<MarathonEpisodeInfo>

        if (effectiveSeasonEps.isNotEmpty()) {
            seasonInfos = MaratonCalculator.extractEpisodeInfo(
                effectiveSeasonEps,
                avgRuntime,
                prefs.fallbackEpisodeMinutes
            )
            allInfos = if (effectiveAllEps === effectiveSeasonEps) {
                val tmdbTotal = lastTmdbRuntime?.totalEpisodes ?: 0
                if (tmdbTotal > seasonInfos.size) {
                    buildAugmentedAllEpisodes(seasonInfos, tmdbTotal, avgRuntime ?: prefs.fallbackEpisodeMinutes)
                } else {
                    seasonInfos
                }
            } else {
                MaratonCalculator.extractEpisodeInfo(
                    effectiveAllEps,
                    avgRuntime,
                    prefs.fallbackEpisodeMinutes
                )
            }
        } else {
            // Series UI confirmed, but adapter uses non-ResultEpisode cards: build synthetic list from visible count or TMDB
            val fallbackCount = countVisibleEpisodeCards(root, pkg)
                .takeIf { it > 0 }
                ?: (lastTmdbRuntime?.totalEpisodes ?: 0)
            if (fallbackCount <= 0) return
            val epMin = avgRuntime ?: prefs.fallbackEpisodeMinutes
            seasonInfos = (1..fallbackCount).map { idx ->
                MarathonEpisodeInfo(
                    id = -idx,
                    season = 1,
                    episode = idx,
                    durationMinutes = epMin,
                    watchedMinutes = 0,
                    isWatched = false
                )
            }
            val tmdbTotal = lastTmdbRuntime?.totalEpisodes ?: fallbackCount
            allInfos = if (tmdbTotal > seasonInfos.size) {
                buildAugmentedAllEpisodes(seasonInfos, tmdbTotal, epMin)
            } else {
                seasonInfos
            }
        }

        val shownInfos = if (prefs.defaultScopeAllSeries && allInfos.size >= seasonInfos.size) allInfos else seasonInfos
        val stats = MaratonCalculator.calculate(shownInfos, prefs.dailyEpisodes, prefs.playbackSpeed)

        val sig = "$rawTitle:${seasonInfos.size}:${allInfos.size}:${stats.remainingEpisodes}:${stats.effectiveRemainingMinutes}:${prefs.dailyEpisodes}:${prefs.playbackSpeed}:${prefs.defaultScopeAllSeries}"
        val currentRoot = fragment.view as? ViewGroup ?: return
        val existing = currentRoot.findViewWithTag<View>(PILL_TAG)
        if (sig == lastSignature && existing != null && existing.isAttachedToWindow && existing.visibility == View.VISIBLE) {
            return
        }
        lastSignature = sig

        val currentTitleView = currentRoot.findViewById<TextView>(titleId) ?: return
        renderPillBelowTitle(
            root = currentRoot,
            titleView = currentTitleView,
            seriesTitle = rawTitle,
            stats = stats,
            seasonInfos = seasonInfos,
            allInfos = allInfos
        )
    }

    private fun buildAugmentedAllEpisodes(
        knownSeason: List<MarathonEpisodeInfo>,
        tmdbTotal: Int,
        defaultMinutes: Int
    ): List<MarathonEpisodeInfo> {
        val result = ArrayList<MarathonEpisodeInfo>(tmdbTotal)
        result.addAll(knownSeason)
        val extra = (tmdbTotal - knownSeason.size).coerceAtLeast(0)
        for (i in 1..extra) {
            result.add(
                MarathonEpisodeInfo(
                    id = -(10_000 + i),
                    season = 0,
                    episode = knownSeason.size + i,
                    durationMinutes = defaultMinutes,
                    watchedMinutes = 0,
                    isWatched = false
                )
            )
        }
        return result
    }

    private fun detectIsSeriesUi(root: ViewGroup, pkg: String): Boolean? {
        val res = root.context.resources
        val seriesIds = listOf("result_play_series", "result_season_button", "result_dub_select", "result_episode_select", "result_episodes_text")
        for (name in seriesIds) {
            val id = res.getIdentifier(name, "id", pkg)
            if (id != 0) {
                val v = root.findViewById<View>(id)
                if (v != null && v.visibility == View.VISIBLE) {
                    if (name == "result_episodes_text") {
                        val txt = (v as? TextView)?.text?.toString()?.trim().orEmpty()
                        if (txt.isNotEmpty()) return true
                    } else {
                        return true
                    }
                }
            }
        }
        val rvId = res.getIdentifier("result_episodes", "id", pkg)
        if (rvId != 0) {
            val rv = root.findViewById<ViewGroup>(rvId)
            if (rv != null && rv.visibility == View.VISIBLE && rv.childCount > 0) return true
        }
        val moviePlayId = res.getIdentifier("result_play_movie", "id", pkg)
        if (moviePlayId != 0) {
            val mv = root.findViewById<View>(moviePlayId)
            if (mv != null && mv.visibility == View.VISIBLE) return false
        }
        return null
    }

    private fun countVisibleEpisodeCards(root: ViewGroup, pkg: String): Int {
        val rvId = root.context.resources.getIdentifier("result_episodes", "id", pkg)
        if (rvId == 0) return 0
        val rv = root.findViewById<ViewGroup>(rvId) ?: return 0
        return try {
            val adapter = rv.javaClass.getMethod("getAdapter").invoke(rv)
            val count = (adapter?.javaClass?.getMethod("getItemCount")?.invoke(adapter) as? Int) ?: 0
            if (count > 0) count else rv.childCount
        } catch (_: Throwable) {
            rv.childCount
        }
    }

    private fun findVerticalInsertTarget(root: ViewGroup, titleView: View): Pair<LinearLayout, Int>? {
        val ctx = root.context
        val pkg = ctx.packageName
        val dataHolderId = ctx.resources.getIdentifier("result_data_holder", "id", pkg)
        val dataHolder = if (dataHolderId != 0) root.findViewById<View>(dataHolderId) as? LinearLayout else null

        // On Android TV (fragment_result_tv.xml), result_data_holder lives inside a GONE legacy block!
        // Only use dataHolder if titleView is actually nested inside a visible dataHolder.
        if (dataHolder != null && dataHolder.isShown && dataHolder.orientation == LinearLayout.VERTICAL) {
            var cur: View? = titleView
            while (cur != null && cur.parent !== dataHolder) {
                cur = cur.parent as? View
            }
            if (cur != null) {
                val idx = (dataHolder.indexOfChild(cur) + 1).coerceIn(0, dataHolder.childCount)
                return dataHolder to idx
            }
        }

        // Walk up ancestors of titleView to find the nearest visible vertical LinearLayout (works on TV & Tablet!)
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

        // Fallback: check result_description's parent if it's a vertical LinearLayout
        val descId = ctx.resources.getIdentifier("result_description", "id", pkg)
        if (descId != 0) {
            val descView = root.findViewById<View>(descId)
            val descParent = descView?.parent
            if (descParent is LinearLayout && descParent.orientation == LinearLayout.VERTICAL) {
                val idx = descParent.indexOfChild(descView).coerceAtLeast(0)
                return descParent to idx
            }
        }
        return null
    }

    private fun renderPillBelowTitle(
        root: ViewGroup,
        titleView: TextView,
        seriesTitle: String,
        stats: MarathonStats,
        seasonInfos: List<MarathonEpisodeInfo>,
        allInfos: List<MarathonEpisodeInfo>
    ) {
        root.findViewWithTag<View>(PILL_TAG)?.let { old ->
            (old.parent as? ViewGroup)?.removeView(old)
        }

        val (targetContainer, baseIdx) = findVerticalInsertTarget(root, titleView) ?: return
        val ctx = root.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val pill = LinearLayout(ctx).apply {
            tag = PILL_TAG
            id = View.generateViewId()
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = createPillBackground(d)
        }

        val scopeHint = if (prefs.defaultScopeAllSeries && allInfos.size > seasonInfos.size) "Tüm Dizi" else "Sezon"
        val labelText = if (stats.remainingEpisodes <= 0) {
            "🏁 $scopeHint tamamlandı • Maraton Planlayıcı ›"
        } else {
            val durStr = MaratonCalculator.formatDuration(stats.effectiveRemainingMinutes)
            "🏁 Kalan ${stats.remainingEpisodes} bölüm ≈ $durStr • ${stats.daysToFinish} günde biter • Planla ›"
        }

        val tv = TextView(ctx).apply {
            text = labelText
            textSize = 12.2f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(ColorStateList.valueOf(Color.parseColor("#E6F4FF")))
            setSingleLine(true)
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

        var insertIdx = baseIdx
        if (insertIdx < targetContainer.childCount) {
            val nextTag = targetContainer.getChildAt(insertIdx)?.tag?.toString().orEmpty()
            if (nextTag.contains("detayplus", ignoreCase = true) || nextTag.contains("badge", ignoreCase = true)) {
                insertIdx++
            }
        }

        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(6)
            bottomMargin = dp(6)
        }

        targetContainer.addView(pill, insertIdx.coerceIn(0, targetContainer.childCount), lp)
        pillRef = WeakReference(pill)
    }

    private fun createPillBackground(density: Float): StateListDrawable {
        val radius = 10f * density
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.parseColor("#DD112236"))
            setStroke((1.2f * density).toInt(), Color.parseColor("#8838BDF8"))
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.parseColor("#FF0284C7"))
            setStroke((2.2f * density).toInt(), Color.WHITE)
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
            try { (p.parent as? ViewGroup)?.removeView(p) } catch (_: Throwable) {}
        }
        pillRef = null
    }

    private fun collectEpisodesFromViews(root: ViewGroup, pkg: String): List<ResultEpisode> {
        val rvCandidates = ArrayList<ViewGroup>()
        val primaryId = root.context.resources.getIdentifier("result_episodes", "id", pkg)
        if (primaryId != 0) {
            root.findViewById<ViewGroup>(primaryId)?.let { rvCandidates.add(it) }
        }
        collectRecyclerViewsRecursive(root, rvCandidates)

        var best = emptyList<ResultEpisode>()
        for (rv in rvCandidates) {
            val adapter = try { rv.javaClass.getMethod("getAdapter").invoke(rv) } catch (_: Throwable) { null }
                ?: continue
            val eps = extractEpisodesFromAdapter(adapter, depth = 0)
            if (eps.size > best.size) {
                best = eps
            }
        }
        return best
    }

    private fun collectRecyclerViewsRecursive(group: ViewGroup, out: MutableList<ViewGroup>) {
        if (group.javaClass.name.contains("RecyclerView") && !out.contains(group)) {
            out.add(group)
        }
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is ViewGroup) {
                collectRecyclerViewsRecursive(child, out)
            }
        }
    }

    private fun extractEpisodesFromAdapter(adapter: Any, depth: Int): List<ResultEpisode> {
        if (depth > 3) return emptyList()

        // 1) ConcatAdapter: unwrap getAdapters()
        try {
            val getAdapters = adapter.javaClass.methods.firstOrNull {
                it.name == "getAdapters" && it.parameterTypes.isEmpty()
            }
            val subAdapters = getAdapters?.invoke(adapter) as? Collection<*>
            if (!subAdapters.isNullOrEmpty()) {
                val combined = ArrayList<ResultEpisode>()
                for (sub in subAdapters) {
                    if (sub != null) combined.addAll(extractEpisodesFromAdapter(sub, depth + 1))
                }
                if (combined.isNotEmpty()) return combined.distinctBy { it.id }
            }
        } catch (_: Throwable) {}

        // 2) Public zero-arg list getters (getCurrentList, getCardList, getItems)
        for (mName in listOf("getCurrentList", "getCardList", "getItems", "getList")) {
            try {
                val m = adapter.javaClass.methods.firstOrNull { it.name == mName && it.parameterTypes.isEmpty() }
                val list = m?.invoke(adapter) as? Collection<*>
                val eps = list?.filterIsInstance<ResultEpisode>().orEmpty()
                if (eps.isNotEmpty()) return eps
            } catch (_: Throwable) {}
        }

        // 3) Declared fields across adapter class hierarchy (including AsyncListDiffer mDiffer)
        var cls: Class<*>? = adapter.javaClass
        while (cls != null && cls != Any::class.java) {
            for (f in cls.declaredFields) {
                try {
                    f.isAccessible = true
                    val v = f.get(adapter) ?: continue
                    if (v is Collection<*>) {
                        val eps = v.filterIsInstance<ResultEpisode>()
                        if (eps.isNotEmpty()) return eps
                    } else if (v.javaClass.simpleName.contains("AsyncListDiffer")) {
                        val cl = v.javaClass.methods.firstOrNull {
                            it.name == "getCurrentList" && it.parameterTypes.isEmpty()
                        }?.invoke(v) as? Collection<*>
                        val eps = cl?.filterIsInstance<ResultEpisode>().orEmpty()
                        if (eps.isNotEmpty()) return eps
                    }
                } catch (_: Throwable) {}
            }
            cls = cls.superclass
        }
        return emptyList()
    }

    private fun collectAllEpisodesFromViewModel(fragment: Fragment): List<ResultEpisode> {
        val candidates = ArrayList<Any>()
        var fCls: Class<*>? = fragment.javaClass
        while (fCls != null && fCls != Any::class.java) {
            for (field in fCls.declaredFields) {
                try {
                    field.isAccessible = true
                    val raw = field.get(fragment) ?: continue
                    val value = unwrapLazyOrLive(raw) ?: continue
                    if (value is Collection<*>) {
                        val eps = value.filterIsInstance<ResultEpisode>()
                        if (eps.isNotEmpty()) return eps
                    }
                    if (value.javaClass.simpleName.contains("ViewModel", ignoreCase = true)) {
                        candidates.add(value)
                    }
                } catch (_: Throwable) {}
            }
            fCls = fCls.superclass
        }

        var best = emptyList<ResultEpisode>()
        for (vm in candidates) {
            var vmCls: Class<*>? = vm.javaClass
            while (vmCls != null && vmCls != Any::class.java) {
                for (field in vmCls.declaredFields) {
                    try {
                        field.isAccessible = true
                        val raw = field.get(vm) ?: continue
                        val unwrapped = unwrapLazyOrLive(raw) ?: continue
                        val extracted = extractEpisodesFromObject(unwrapped, depth = 0)
                        if (extracted.size > best.size) {
                            best = extracted
                        }
                    } catch (_: Throwable) {}
                }
                vmCls = vmCls.superclass
            }
        }
        return best.distinctBy { it.id }
    }

    private fun unwrapLazyOrLive(obj: Any): Any? {
        if (obj is Lazy<*>) {
            return try { obj.value } catch (_: Throwable) { null }
        }
        return try {
            val getVal = obj.javaClass.methods.firstOrNull {
                it.name == "getValue" && it.parameterTypes.isEmpty()
            }
            if (getVal != null) getVal.invoke(obj) else obj
        } catch (_: Throwable) {
            obj
        }
    }

    private fun extractEpisodesFromObject(obj: Any, depth: Int): List<ResultEpisode> {
        if (depth > 2) return emptyList()
        when (obj) {
            is Collection<*> -> {
                val direct = obj.filterIsInstance<ResultEpisode>()
                if (direct.isNotEmpty()) return direct
            }
            is Map<*, *> -> {
                val flat = ArrayList<ResultEpisode>()
                for (v in obj.values) {
                    if (v != null) flat.addAll(extractEpisodesFromObject(v, depth + 1))
                }
                if (flat.isNotEmpty()) return flat
            }
        }
        // Check Resource.Success(value) wrapper in CloudStream
        if (obj.javaClass.simpleName == "Success") {
            try {
                val valField = obj.javaClass.declaredFields.firstOrNull { it.name == "value" }
                valField?.isAccessible = true
                val inner = valField?.get(obj)
                if (inner != null) {
                    val direct = extractEpisodesFromObject(inner, depth + 1)
                    if (direct.isNotEmpty()) return direct
                    // Also check fields of inner (e.g. LoadResponse / PageHolder)
                    for (f in inner.javaClass.declaredFields) {
                        f.isAccessible = true
                        val fv = f.get(inner) ?: continue
                        val sub = extractEpisodesFromObject(fv, depth + 1)
                        if (sub.isNotEmpty()) return sub
                    }
                }
            } catch (_: Throwable) {}
        }
        return emptyList()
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
            if (currentActivityRef?.get() === activity) currentActivityRef = null
        }
    }

    private val fragmentCallbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
            if (isResultFragment(f)) {
                startWatchingResultPage(f)
            }
        }
        override fun onFragmentStarted(fm: FragmentManager, f: Fragment) {
            if (isResultFragment(f)) {
                startWatchingResultPage(f)
            }
        }
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
            if (isResultFragment(f)) {
                startWatchingResultPage(f)
            }
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            if (activeFragmentRef?.get() === f) {
                monitorJob?.cancel()
                monitorJob = null
                activeFragmentRef = null
                removePill()
            }
        }
    }

    companion object {
        private const val PILL_TAG = "maraton_summary_pill_v2"
    }
}
