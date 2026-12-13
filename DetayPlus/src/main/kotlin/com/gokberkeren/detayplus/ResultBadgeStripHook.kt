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
 * DetayPlus (v4):
 *  - Two-stage instant rendering: TMDB %, Turkish release date, and runtime/seasons appear immediately
 *    (~300ms), while IMDb score fetches in parallel and updates the badge strip smoothly without blocking.
 *  - Reads direct `imdbId` (`tt...`) from CloudStream's ResultViewModel / LoadResponse when available
 *    for 100% exact matches.
 *  - Full lifecycle hooks (`onFragmentViewCreated`, `onFragmentStarted`, `onFragmentResumed`) + reverse
 *    FragmentManager scan so stacked TV detail pages (`ResultFragmentTv`) always attach reliably.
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
    private var imdbJob: Job? = null

    private var resolvedSignature: String = ""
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
        imdbJob?.cancel()
        imdbJob = null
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
        resolvedSignature = ""
        resolvedMeta = null
        val frag = activeFragmentRef?.get()
        if (frag != null && prefs.enabled) {
            startWatchingResultPage(frag, forceRestart = true)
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
        if (f.javaClass.simpleName.startsWith("ResultFragment")) return true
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

    private fun startWatchingResultPage(fragment: Fragment, forceRestart: Boolean = false) {
        if (!forceRestart && activeFragmentRef?.get() === fragment && monitorJob?.isActive == true) return
        monitorJob?.cancel()
        imdbJob?.cancel()
        activeFragmentRef = WeakReference(fragment)
        resolvedSignature = ""
        resolvedMeta = null
        if (!prefs.enabled) return

        monitorJob = scope.launch {
            var unknownTypeWaitTicks = 0
            while (isActive && fragment.isAdded) {
                if (prefs.enabled) {
                    val root = fragment.view as? ViewGroup
                    val isSeriesHint = if (root != null) detectIsSeries(root, root.context.packageName) else null
                    if (isSeriesHint == null && unknownTypeWaitTicks < 2) {
                        // Give ResultFragmentTv / Phone 1-2 short ticks (~500ms) to finish inflating series/movie views
                        unknownTypeWaitTicks++
                    } else {
                        tryResolveAndRender(fragment, isSeriesHint)
                        val meta = resolvedMeta
                        if (meta != null && meta.isSeries && meta.tmdbId > 0) {
                            decorateVisibleEpisodeCards(fragment, meta.tmdbId)
                        }
                    }
                } else {
                    removeStrip()
                }
                delay(500L)
            }
        }
    }

    private suspend fun tryResolveAndRender(fragment: Fragment, isSeriesHint: Boolean?) {
        val root = fragment.view as? ViewGroup ?: return
        val ctx = root.context ?: return
        val pkg = ctx.packageName

        val titleId = ctx.resources.getIdentifier("result_title", "id", pkg)
        if (titleId == 0) return
        val titleView = root.findViewById<TextView>(titleId) ?: return
        val rawTitle = titleView.text?.toString()?.trim().orEmpty()
        if (rawTitle.isEmpty()) return

        val yearId = ctx.resources.getIdentifier("result_meta_year", "id", pkg)
        val yearHint = if (yearId != 0) root.findViewById<TextView>(yearId)?.text?.toString()?.trim() else null
        val directImdbId = extractImdbIdFromFragment(fragment)

        val currentSig = "$rawTitle|${yearHint.orEmpty()}|${isSeriesHint ?: "?"}|${directImdbId.orEmpty()}"
        val existing = root.findViewWithTag<View>(STRIP_TAG)
        if (currentSig == resolvedSignature && existing != null && existing.isAttachedToWindow && existing.visibility == View.VISIBLE) {
            return
        }

        // Stage 1: Fast TMDB badges
        val fastMeta = engine.resolveFastMeta(rawTitle, yearHint, isSeriesHint, directImdbId)
        if (fastMeta == null || !fastMeta.hasAnyData() || !fragment.isAdded) return

        resolvedSignature = currentSig
        resolvedMeta = fastMeta

        val currentRoot = fragment.view as? ViewGroup ?: return
        val currentTitleView = currentRoot.findViewById<TextView>(titleId) ?: return
        renderStripBelowTitle(currentRoot, currentTitleView, fastMeta)

        // Stage 2: Parallel non-blocking IMDb score fetch if not already cached
        if (fastMeta.imdbScore == null && !fastMeta.imdbId.isNullOrBlank()) {
            imdbJob?.cancel()
            imdbJob = scope.launch {
                val score = engine.fetchImdbScoreOnly(fastMeta.imdbId, fastMeta.isSeries)
                if (score != null && fragment.isAdded && resolvedSignature == currentSig) {
                    val updated = fastMeta.copy(imdbScore = score)
                    resolvedMeta = updated
                    val r2 = fragment.view as? ViewGroup ?: return@launch
                    val t2 = r2.findViewById<TextView>(titleId) ?: return@launch
                    renderStripBelowTitle(r2, t2, updated)
                }
            }
        }
    }

    private fun extractImdbIdFromFragment(fragment: Fragment): String? {
        return try {
            var fCls: Class<*>? = fragment.javaClass
            while (fCls != null && fCls != Any::class.java) {
                for (field in fCls.declaredFields) {
                    field.isAccessible = true
                    val raw = field.get(fragment) ?: continue
                    val value = unwrapValue(raw) ?: continue
                    findImdbStringInObject(value, depth = 0)?.let { return it }
                    if (value.javaClass.simpleName.contains("ViewModel", ignoreCase = true)) {
                        var vmCls: Class<*>? = value.javaClass
                        while (vmCls != null && vmCls != Any::class.java) {
                            for (vf in vmCls.declaredFields) {
                                vf.isAccessible = true
                                val vRaw = try { vf.get(value) } catch (_: Throwable) { null } ?: continue
                                val vUnwrapped = unwrapValue(vRaw) ?: continue
                                findImdbStringInObject(vUnwrapped, depth = 0)?.let { return it }
                            }
                            vmCls = vmCls.superclass
                        }
                    }
                }
                fCls = fCls.superclass
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun unwrapValue(obj: Any): Any? {
        if (obj is Lazy<*>) return try { obj.value } catch (_: Throwable) { null }
        return try {
            val m = obj.javaClass.methods.firstOrNull { it.name == "getValue" && it.parameterTypes.isEmpty() }
            if (m != null) m.invoke(obj) else obj
        } catch (_: Throwable) {
            obj
        }
    }

    private fun findImdbStringInObject(obj: Any, depth: Int): String? {
        if (depth > 2) return null
        if (obj is String) {
            return IMDB_ID_REGEX.find(obj)?.value
        }
        if (obj is Map<*, *>) {
            for (v in obj.values) {
                if (v is String) IMDB_ID_REGEX.find(v)?.value?.let { return it }
            }
            return null
        }
        val pkgName = obj.javaClass.name
        if (!pkgName.startsWith("com.lagradost")) return null

        for (f in obj.javaClass.declaredFields) {
            try {
                if (f.name.contains("imdb", ignoreCase = true) ||
                    f.name.contains("sync", ignoreCase = true) ||
                    f.name == "value" ||
                    f.name.contains("url", ignoreCase = true)
                ) {
                    f.isAccessible = true
                    val fv = f.get(obj) ?: continue
                    findImdbStringInObject(fv, depth + 1)?.let { return it }
                }
            } catch (_: Throwable) {}
        }
        return null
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

        val visiblePairs = ArrayList<Triple<View, Int, Int>>()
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
                    val base = cur.substringBefore(DATE_SEP)
                    epTextView.text = "$base$DATE_SEP$airDate"
                }
            }
        }
    }

    private fun readAdapterEpisodes(rv: ViewGroup): List<ResultEpisode> {
        return try {
            val adapter = rv.javaClass.getMethod("getAdapter").invoke(rv) ?: return emptyList()
            extractEpisodesFromAdapter(adapter, depth = 0)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun extractEpisodesFromAdapter(adapter: Any, depth: Int): List<ResultEpisode> {
        if (depth > 3) return emptyList()
        try {
            val sub = adapter.javaClass.methods.firstOrNull {
                it.name == "getAdapters" && it.parameterTypes.isEmpty()
            }?.invoke(adapter) as? Collection<*>
            if (!sub.isNullOrEmpty()) {
                val out = ArrayList<ResultEpisode>()
                for (a in sub) if (a != null) out.addAll(extractEpisodesFromAdapter(a, depth + 1))
                if (out.isNotEmpty()) return out
            }
        } catch (_: Throwable) {}

        for (mName in listOf("getCurrentList", "getCardList", "getItems")) {
            try {
                val list = adapter.javaClass.methods.firstOrNull {
                    it.name == mName && it.parameterTypes.isEmpty()
                }?.invoke(adapter) as? Collection<*>
                val eps = list?.filterIsInstance<ResultEpisode>().orEmpty()
                if (eps.isNotEmpty()) return eps
            } catch (_: Throwable) {}
        }

        var cls: Class<*>? = adapter.javaClass
        while (cls != null && cls != Any::class.java) {
            for (f in cls.declaredFields) {
                try {
                    f.isAccessible = true
                    val v = f.get(adapter) ?: continue
                    if (v is Collection<*>) {
                        val eps = v.filterIsInstance<ResultEpisode>()
                        if (eps.isNotEmpty()) return eps
                    }
                } catch (_: Throwable) {}
            }
            cls = cls.superclass
        }
        return emptyList()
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
        val res = root.context.resources
        for (name in listOf("result_play_series", "result_season_button", "result_dub_select", "result_episode_select", "result_episodes_text")) {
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
            val rvView = root.findViewById<ViewGroup>(rvId)
            if (rvView != null && rvView.visibility == View.VISIBLE && rvView.childCount > 0) return true
        }
        val moviePlayId = res.getIdentifier("result_play_movie", "id", pkg)
        if (moviePlayId != 0) {
            val movieView = root.findViewById<View>(moviePlayId)
            if (movieView != null && movieView.visibility == View.VISIBLE) return false
        }
        return null
    }

    private fun findVerticalInsertTarget(root: ViewGroup, titleView: View): Pair<LinearLayout, Int>? {
        val ctx = root.context
        val pkg = ctx.packageName
        val dataHolderId = ctx.resources.getIdentifier("result_data_holder", "id", pkg)
        val dataHolder = if (dataHolderId != 0) root.findViewById<View>(dataHolderId) as? LinearLayout else null

        // On Phone/Tablet, result_title lives inside result_data_holder.
        // On Android TV (fragment_result_tv.xml), result_data_holder is inside a GONE legacy block while
        // the visible result_title lives in a separate vertical LinearLayout under result_finish_loading!
        // Therefore, ONLY use dataHolder when titleView is actually an ancestor inside a visible dataHolder.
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
                imdbJob?.cancel()
                stripRef = null
                activeFragmentRef = null
                resolvedSignature = ""
                resolvedMeta = null
            }
        }
    }

    companion object {
        private const val STRIP_TAG = "superen_detayplus_strip"
        private const val DATE_SEP = " • "
        private val IMDB_ID_REGEX = Regex("""\btt\d{6,10}\b""")
    }
}
