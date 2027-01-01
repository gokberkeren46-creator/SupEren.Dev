package com.gokberkeren.superentema

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.FocusFinder
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.AbsSeekBar
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import com.lagradost.cloudstream3.ui.player.AbstractPlayerFragment
import com.lagradost.cloudstream3.ui.quicksearch.QuickSearchFragment
import com.lagradost.cloudstream3.ui.settings.Globals
import com.lagradost.cloudstream3.utils.DataStore
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap

/**
 * SupEren v2.0 (v7) layout, smart actions & accent hook:
 *  - Tablet / Phone: Always-visible Floating Bottom Dock on non-fullscreen screens.
 *  - Android TV: Full-screen edge-to-edge, auto-hidden while browsing posters, summoned via Left at edge or Back on root tabs.
 *  - v7 Smart Dock Actions:
 *      1) Moves Home Source Picker (`Kaynak`) right into the bottom dock and hides the floating `home_api_fab`.
 *      2) Makes Search tab open fast single-provider `QuickSearch` for the active Home source on tap,
 *         while Long-Press opens Global Search across all providers.
 *      3) Integrates both `Ne İzlesem` (`superen.dock.center_action`) and `İzleme Günlüğü` (`superen.dock.watchlog_action`).
 */
class FloatingDockHook(private val prefs: TemaPrefs) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var registeredApp: Application? = null
    private val registeredActivities = Collections.newSetFromMap(WeakHashMap<FragmentActivity, Boolean>())
    private val wrappedWindows = WeakHashMap<FragmentActivity, DockWindowCallback>()
    private var currentActivityRef: WeakReference<FragmentActivity>? = null

    private var dockHost: ViewGroup? = null
    private var dockOverlay: FrameLayout? = null
    private var dockPill: LinearLayout? = null
    private var navRailRef: WeakReference<View>? = null
    private var navBottomRef: WeakReference<View>? = null
    private var navHostRef: WeakReference<View>? = null
    private var focusOutlineRef: WeakReference<ImageView>? = null
    private var lastContentFocusRef: WeakReference<View>? = null

    private var navItems: List<DockItem> = emptyList()
    private val tabViews = mutableMapOf<Int, TabViewHolder>()
    private var builtSignature: String = ""
    private var searchNavItemId: Int = -1
    private var homeNavItemId: Int = -1

    @Volatile
    private var unloaded: Boolean = false

    private var isAttaching: Boolean = false

    @Volatile
    private var selectedItemId: Int = -1

    @Volatile
    private var focusedDockItemId: Int = -1

    @Volatile
    private var tvDockVisible: Boolean = false

    private var origRailVisibility: Int? = null
    private var origBottomVisibility: Int? = null
    private var origHostMarginStart: Int? = null

    private val hostLayoutGuard = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
        if (unloaded || !prefs.enabled) return@OnLayoutChangeListener
        val act = currentActivity() ?: return@OnLayoutChangeListener
        if (!isFullscreenActive(act)) {
            zeroHostStartMargin(v)
        }
    }

    private val railVisibilityGuard = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
        if (unloaded || !prefs.enabled) return@OnLayoutChangeListener
        if (v.visibility != View.GONE) {
            v.visibility = View.GONE
        }
    }

    private val enforceRunnable = object : Runnable {
        override fun run() {
            if (unloaded) return
            enforceState()
            mainHandler.postDelayed(this, 450L)
        }
    }

    private val dockRefreshRunnable = Runnable {
        if (!unloaded) {
            currentActivity()?.let { ensureAttached(it) }
        }
    }

    fun register(application: Application, initialActivity: Activity?) {
        registeredApp = application
        System.getProperties()[PROP_DOCK_ACTIVE] = prefs.enabled
        System.getProperties()[PROP_DOCK_REFRESH] = Runnable {
            mainHandler.removeCallbacks(dockRefreshRunnable)
            mainHandler.post(dockRefreshRunnable)
        }
        application.registerActivityLifecycleCallbacks(activityCallbacks)
        (initialActivity as? FragmentActivity)?.let { attachToActivity(it) }
        mainHandler.postDelayed(enforceRunnable, 300L)
    }

    fun unregister() {
        unloaded = true
        System.getProperties().remove(PROP_DOCK_ACTIVE)
        System.getProperties().remove(PROP_DOCK_REFRESH)
        mainHandler.removeCallbacks(enforceRunnable)
        mainHandler.removeCallbacks(dockRefreshRunnable)
        registeredApp?.let {
            try { it.unregisterActivityLifecycleCallbacks(activityCallbacks) } catch (_: Throwable) {}
        }
        registeredApp = null
        mainHandler.post {
            currentActivity()?.let { restoreHomeSourceFab(it) }
            for (act in registeredActivities.toList()) {
                try { act.supportFragmentManager.unregisterFragmentLifecycleCallbacks(fragmentCallbacks) } catch (_: Throwable) {}
                unwrapWindowCallback(act)
            }
            registeredActivities.clear()
            wrappedWindows.clear()
            restoreNativeNav()
            detachDock()
        }
    }

    fun currentActivity(): FragmentActivity? = currentActivityRef?.get()?.takeIf {
        !it.isFinishing && !it.isDestroyed
    }

    fun isTvMode(context: Context? = currentActivity()): Boolean {
        try {
            if (Globals.isLayout(Globals.TV or Globals.EMULATOR)) return true
        } catch (_: Throwable) {
        }
        if (focusOutlineRef?.get() != null) return true
        val uiMode = context?.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        return uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    fun refreshTheme() {
        mainHandler.post {
            if (unloaded) return@post
            System.getProperties()[PROP_DOCK_ACTIVE] = prefs.enabled
            val act = currentActivity()
            if (!prefs.enabled) {
                tvDockVisible = false
                if (act != null) restoreHomeSourceFab(act)
                restoreNativeNav()
                dockOverlay?.visibility = View.GONE
                return@post
            }
            if (act != null) {
                if (!prefs.dockSmartActions) restoreHomeSourceFab(act)
                detachDock()
                ensureAttached(act)
            }
            applyAccentAndStyle()
            enforceState(allowAttach = false)
        }
    }

    private fun attachToActivity(activity: FragmentActivity) {
        if (unloaded) return
        currentActivityRef = WeakReference(activity)
        if (registeredActivities.add(activity)) {
            activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragmentCallbacks, true)
        }
        if (activity.javaClass.name.contains("MainActivity")) {
            wrapWindowCallback(activity)
            mainHandler.post { ensureAttached(activity) }
        }
    }

    private fun wrapWindowCallback(activity: FragmentActivity) {
        val window = activity.window ?: return
        val current = window.callback ?: return
        if (current is DockWindowCallback) return
        val wrapper = DockWindowCallback(current, activity)
        window.callback = wrapper
        wrappedWindows[activity] = wrapper
    }

    private fun unwrapWindowCallback(activity: FragmentActivity) {
        val window = activity.window ?: return
        val current = window.callback
        if (current is DockWindowCallback) {
            window.callback = current.base
        }
        wrappedWindows.remove(activity)
    }

    private fun ensureAttached(activity: FragmentActivity) {
        if (unloaded || !prefs.enabled || isAttaching) return
        if (activity.isFinishing || activity.isDestroyed) return
        isAttaching = true
        try {
            ensureAttachedInternal(activity)
        } finally {
            isAttaching = false
        }
    }

    private fun ensureAttachedInternal(activity: FragmentActivity) {
        if (unloaded || !prefs.enabled) return
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return

        val rail = findViewByEntryName(content, "nav_rail_view")
        val bottom = findViewByEntryName(content, "nav_view")
        val navHost = findViewByEntryName(content, "nav_host_fragment")
        val outline = findViewByEntryName(content, "focus_outline") as? ImageView

        if (outline != null) {
            focusOutlineRef = WeakReference(outline)
        }
        if (rail != null && navRailRef?.get() !== rail) {
            navRailRef?.get()?.removeOnLayoutChangeListener(railVisibilityGuard)
            navRailRef = WeakReference(rail)
            if (origRailVisibility == null) origRailVisibility = rail.visibility
            rail.addOnLayoutChangeListener(railVisibilityGuard)
        }
        if (bottom != null && navBottomRef?.get() !== bottom) {
            navBottomRef = WeakReference(bottom)
            if (origBottomVisibility == null) origBottomVisibility = bottom.visibility
        }
        if (navHost != null && navHostRef?.get() !== navHost) {
            navHostRef?.get()?.removeOnLayoutChangeListener(hostLayoutGuard)
            navHostRef = WeakReference(navHost)
            val lp = navHost.layoutParams as? ViewGroup.MarginLayoutParams
            if (lp != null && lp.marginStart > 0 && origHostMarginStart == null) {
                origHostMarginStart = lp.marginStart
            }
            navHost.addOnLayoutChangeListener(hostLayoutGuard)
        }

        val sourceNav = rail ?: bottom ?: return
        val rawItems = extractMenuItems(sourceNav, activity)
        if (rawItems.isEmpty()) return

        homeNavItemId = rawItems.first().id
        searchNavItemId = rawItems.firstOrNull { it.isSearch }?.id ?: -1

        val homeItem = rawItems.first()
        val searchItem = rawItems.firstOrNull { it.isSearch }
        val tailNativeItems = rawItems.filter { it.id != homeItem.id && it.id != searchItem?.id }

        // Deterministic dock order:
        // [Ana Sayfa] -> [🔍 Arama] -> [🌐 Kaynak] -> [🎲 Ne İzlesem] -> [(⬇️ İndirilenler)] -> [📊 Günlük] -> [⚙️ Ayarlar]
        val extracted = ArrayList<DockItem>()
        extracted.add(homeItem)
        if (searchItem != null) {
            extracted.add(searchItem)
        }
        if (prefs.dockSmartActions && !hasComposeHomepage) {
            extracted.add(DockItem(SOURCE_PICKER_ID, "Kaynak", makeGlobeSourceDrawable()))
        }
        val centerAction = readBridgeAction(PROP_CENTER_ACTION, "Ne İzlesem")
        if (centerAction != null) {
            extracted.add(DockItem(CENTER_ACTION_ID, centerAction.first, makeDiceDrawable()))
        }
        if (tailNativeItems.size > 1) {
            // Keep middle native items (e.g. Downloads on Tablet) before WatchLog & Settings
            extracted.addAll(tailNativeItems.dropLast(1))
        }
        val watchLogAction = readBridgeAction(PROP_WATCHLOG_ACTION, "Günlük")
        if (watchLogAction != null) {
            extracted.add(DockItem(WATCHLOG_ACTION_ID, watchLogAction.first, makeWatchLogDrawable()))
        }
        if (tailNativeItems.isNotEmpty()) {
            extracted.add(tailNativeItems.last()) // Settings always last
        }

        val sig = "${prefs.scaleKey}|tv=${isTvMode(activity)}|smart=${prefs.dockSmartActions}|ids=${extracted.joinToString(",") { it.id.toString() }}"
        val existingOverlay = dockOverlay
        if (dockHost === content &&
            existingOverlay != null &&
            existingOverlay.parent === content &&
            builtSignature == sig
        ) {
            applyAccentAndStyle()
            enforceState(allowAttach = false)
            return
        }

        navItems = extracted
        builtSignature = sig
        selectedItemId = readSelectedItemId(sourceNav) ?: homeNavItemId
        if (focusedDockItemId == -1) focusedDockItemId = selectedItemId
        buildDock(content)
        applyAccentAndStyle()
        enforceState(allowAttach = false)
    }

    private fun buildDock(container: ViewGroup) {
        val savedSig = builtSignature
        detachDock()
        builtSignature = savedSig

        val ctx = container.context
        val d = ctx.resources.displayMetrics.density
        val scale = prefs.currentScale().factor
        fun sdp(v: Float): Int = (v * d * scale).toInt()
        fun dp(v: Float): Int = (v * d).toInt()

        val overlay = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            elevation = dp(120f).toFloat()
            translationZ = dp(120f).toFloat()
            isClickable = false
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }

        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(sdp(9f), sdp(7f), sdp(9f), sdp(7f))
            elevation = dp(24f).toFloat()
            translationZ = dp(24f).toFloat()
        }

        tabViews.clear()
        navItems.forEach { item ->
            val tab = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                tag = "tv_no_focus_tag"
                isClickable = true
                isFocusable = true
                isFocusableInTouchMode = false
                setPadding(sdp(11f), sdp(9f), sdp(11f), sdp(9f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = sdp(2.5f)
                    marginEnd = sdp(2.5f)
                }
                setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) {
                        focusedDockItemId = item.id
                        applyAccentAndStyle()
                    } else if (tvDockVisible) {
                        mainHandler.post {
                            if (tvDockVisible && dockPill?.hasFocus() != true) {
                                closeTvDock(restoreFocus = false)
                            } else {
                                applyAccentAndStyle()
                            }
                        }
                    }
                }
                setOnClickListener {
                    if (isTvMode(ctx)) {
                        focusedDockItemId = item.id
                        activateFocusedDockTab(longPressed = false)
                    } else {
                        handleDockItemClick(item.id, longPressed = false)
                    }
                }
                setOnLongClickListener {
                    if (item.id == searchNavItemId && prefs.dockSmartActions) {
                        if (isTvMode(ctx)) {
                            focusedDockItemId = item.id
                            activateFocusedDockTab(longPressed = true)
                        } else {
                            handleDockItemClick(item.id, longPressed = true)
                        }
                        true
                    } else {
                        false
                    }
                }
            }

            val iconView = ImageView(ctx).apply {
                val iconCopy = item.icon?.constantState?.newDrawable()?.mutate() ?: item.icon?.mutate()
                setImageDrawable(iconCopy)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(sdp(21f), sdp(21f))
            }

            val titleView = TextView(ctx).apply {
                text = item.title
                textSize = 12f * scale
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                setPadding(sdp(7f), 0, sdp(2f), 0)
            }

            tab.addView(iconView)
            tab.addView(titleView)
            pill.addView(tab)
            tabViews[item.id] = TabViewHolder(tab, iconView, titleView)
        }

        overlay.addView(
            pill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = dp(18f)
            }
        )

        if (isTvMode(ctx) && !tvDockVisible) {
            overlay.visibility = View.GONE
        }

        container.addView(overlay)
        overlay.bringToFront()
        dockHost = container
        dockOverlay = overlay
        dockPill = pill
    }

    private fun handleDockItemClick(itemId: Int, longPressed: Boolean) {
        when (itemId) {
            CENTER_ACTION_ID -> {
                readBridgeAction(PROP_CENTER_ACTION, "Ne İzlesem")?.second?.run()
                return
            }
            WATCHLOG_ACTION_ID -> {
                readBridgeAction(PROP_WATCHLOG_ACTION, "Günlük")?.second?.run()
                return
            }
            SOURCE_PICKER_ID -> {
                triggerSourcePicker()
                return
            }
            searchNavItemId -> {
                if (prefs.dockSmartActions && !longPressed) {
                    if (openSingleProviderQuickSearch()) return
                } else if (prefs.dockSmartActions && longPressed) {
                    currentActivity()?.let {
                        Toast.makeText(it, "🌐 Tüm Eklentilerde Genel Arama", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        switchNativeTab(itemId)
    }

    private fun switchNativeTab(itemId: Int) {
        selectedItemId = itemId
        focusedDockItemId = itemId
        applyAccentAndStyle()
        val act = currentActivity()
        val isLand = act?.resources?.configuration?.orientation == Configuration.ORIENTATION_LANDSCAPE
        val targetNav = (if (isLand == true) navRailRef?.get() else navBottomRef?.get())
            ?: navRailRef?.get()
            ?: navBottomRef?.get()
            ?: return
        try {
            val setter = targetNav.javaClass.getMethod("setSelectedItemId", Int::class.javaPrimitiveType)
            setter.invoke(targetNav, itemId)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to switch tab $itemId", t)
        }
    }

    private fun triggerSourcePicker() {
        val act = currentActivity() ?: return
        val homeFrag = findVisibleOrAddedHomeFragment(act.supportFragmentManager)
        if (homeFrag != null && homeFrag.isVisible) {
            invokeHomeSourceDialog(homeFrag)
        } else {
            if (homeNavItemId != -1) {
                switchNativeTab(homeNavItemId)
            }
            mainHandler.postDelayed({
                val hf = currentActivity()?.let { findVisibleOrAddedHomeFragment(it.supportFragmentManager) }
                if (hf != null) invokeHomeSourceDialog(hf)
            }, 240L)
        }
    }

    private val hasComposeHomepage: Boolean by lazy {
        try {
            Class.forName("com.lagradost.cloudstream3.ui.home.HomeFragment2", false, javaClass.classLoader)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun findComposeHomeViewModel(homeFragment: Fragment): Any? {
        return try {
            val store = homeFragment.viewModelStore
            var cls: Class<*>? = store.javaClass
            while (cls != null) {
                for (f in cls.declaredFields) {
                    if (!Map::class.java.isAssignableFrom(f.type)) continue
                    f.isAccessible = true
                    val map = f.get(store) as? Map<*, *> ?: continue
                    val vm = map.values.firstOrNull {
                        it != null && it.javaClass.name == "com.lagradost.cloudstream4.viewmodels.HomeViewModel"
                    }
                    if (vm != null) return vm
                }
                cls = cls.superclass
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun invokeHomeSourceDialog(homeFragment: Fragment) {
        try {
            // 1) New Compose HomeFragment2 (2027-01-01+): dispatch HomeAction.OpenApiDialog on HomeViewModel
            val composeVm = findComposeHomeViewModel(homeFragment)
            if (composeVm != null) {
                val cl = composeVm.javaClass.classLoader
                val actionCls = Class.forName(
                    "com.lagradost.cloudstream4.viewmodels.HomeAction\$OpenApiDialog",
                    false,
                    cl
                )
                val actionInst = actionCls.getDeclaredField("INSTANCE").get(null)
                val onAction = composeVm.javaClass.methods.firstOrNull {
                    it.name == "onAction" && it.parameterCount == 1
                }
                if (actionInst != null && onAction != null) {
                    onAction.invoke(composeVm, actionInst)
                    return
                }
            }

            // 2) Legacy XML HomeFragment (pre-2027-01-01 TV APK)
            val root = homeFragment.view
            val ctx = homeFragment.context ?: return
            val pkg = ctx.packageName
            val fabId = ctx.resources.getIdentifier("home_api_fab", "id", pkg)
            val changeBtnId = ctx.resources.getIdentifier("home_change_api", "id", pkg)
            val fab = if (fabId != 0 && root != null) root.findViewById<View>(fabId) else null
            val changeBtn = if (changeBtnId != 0 && root != null) root.findViewById<View>(changeBtnId) else null

            // Prefer invoking HomeFragment.apiChangeClickListener directly (works even when FAB is hidden!)
            val field = homeFragment.javaClass.declaredFields.firstOrNull { it.name == "apiChangeClickListener" }
            if (field != null) {
                field.isAccessible = true
                val listener = field.get(homeFragment) as? View.OnClickListener
                if (listener != null) {
                    listener.onClick(fab ?: changeBtn ?: root)
                    return
                }
            }
            when {
                fab != null && fab.performClick() -> return
                changeBtn != null && changeBtn.performClick() -> return
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to invoke source picker", t)
        }
    }

    private fun openSingleProviderQuickSearch(): Boolean {
        val act = currentActivity() ?: return false
        val apiName = readActiveHomeApiName(act)
            ?.trim()
            ?.removeSurrounding("\"")
            ?.takeIf { it.isNotBlank() && !it.equals("none", true) && !it.equals("random", true) }
            ?: return false
        return try {
            QuickSearchFragment.pushSearch(act, "", arrayOf(apiName))
            true
        } catch (t: Throwable) {
            Log.w(TAG, "QuickSearch failed, falling back to global search", t)
            false
        }
    }

    private fun readSelectedAccountIndex(): Int {
        return try {
            val helperCls = Class.forName("com.lagradost.cloudstream3.utils.DataStoreHelper")
            val inst = helperCls.getDeclaredField("INSTANCE").get(null)
            val getter = helperCls.methods.firstOrNull { it.name == "getSelectedKeyIndex" && it.parameterCount == 0 }
            (getter?.invoke(inst) as? Int) ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun readActiveHomeApiName(activity: FragmentActivity): String? {
        val homeFrag = findVisibleOrAddedHomeFragment(activity.supportFragmentManager)
        if (homeFrag != null) {
            // 1) New Compose HomeFragment2: HomeViewModel.state.value.activeApi
            try {
                val vm = findComposeHomeViewModel(homeFrag)
                if (vm != null) {
                    val stateFlow = vm.javaClass.methods.firstOrNull {
                        it.name == "getState" && it.parameterCount == 0
                    }?.invoke(vm)
                    val stateVal = stateFlow?.javaClass?.methods?.firstOrNull {
                        it.name == "getValue" && it.parameterCount == 0
                    }?.invoke(stateFlow)
                    val activeApi = stateVal?.javaClass?.methods?.firstOrNull {
                        it.name == "getActiveApi" && it.parameterCount == 0
                    }?.invoke(stateVal) as? String
                    if (!activeApi.isNullOrBlank()) return activeApi
                }
            } catch (_: Throwable) {}

            // 2) Legacy XML HomeFragment: currentApiName
            try {
                val f = homeFrag.javaClass.declaredFields.firstOrNull { it.name == "currentApiName" }
                if (f != null) {
                    f.isAccessible = true
                    val v = f.get(homeFrag) as? String
                    if (!v.isNullOrBlank()) return v
                }
            } catch (_: Throwable) {}
        }
        // 3) Fallback to DataStore key used by CloudStream's HomeViewModel (strip JSON quotes from new AndroidAccountPreferenceStore!)
        return try {
            val sp = with(DataStore) { activity.getSharedPrefs() }
            val acctKey = "${readSelectedAccountIndex()}/home_api_used"
            val raw = (sp.all[acctKey] as? String)
                ?: (sp.all.entries.firstOrNull { it.key.endsWith("home_api_used") && it.value is String }?.value as? String)
            raw?.trim()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun findVisibleOrAddedHomeFragment(fm: FragmentManager): Fragment? {
        val list = try { fm.fragments } catch (_: Throwable) { return null }
        for (f in list) {
            if (f == null || !f.isAdded) continue
            val simple = f.javaClass.simpleName
            if (simple == "HomeFragment" || simple == "HomeFragment2") return f
            val childFm = try { f.childFragmentManager } catch (_: Throwable) { null }
            if (childFm != null) {
                val nested = findVisibleOrAddedHomeFragment(childFm)
                if (nested != null) return nested
            }
        }
        return null
    }

    private fun hideHomeSourceFabIfNeeded(activity: FragmentActivity) {
        val homeFrag = findVisibleOrAddedHomeFragment(activity.supportFragmentManager) ?: return
        val root = homeFrag.view ?: return
        val ctx = root.context
        val pkg = ctx.packageName
        val shouldHide = prefs.enabled && prefs.dockSmartActions

        for (entry in listOf("home_api_fab", "home_change_api")) {
            val id = ctx.resources.getIdentifier(entry, "id", pkg)
            if (id != 0) {
                val v = root.findViewById<View>(id) ?: continue
                if (shouldHide) {
                    if (v.visibility == View.VISIBLE) {
                        v.tag = HIDDEN_BY_SUPEREN_TAG
                        v.visibility = View.GONE
                    }
                } else if (v.tag == HIDDEN_BY_SUPEREN_TAG) {
                    v.tag = null
                    v.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun restoreHomeSourceFab(activity: FragmentActivity) {
        val homeFrag = findVisibleOrAddedHomeFragment(activity.supportFragmentManager) ?: return
        val root = homeFrag.view ?: return
        val ctx = root.context
        val pkg = ctx.packageName
        for (entry in listOf("home_api_fab", "home_change_api")) {
            val id = ctx.resources.getIdentifier(entry, "id", pkg)
            if (id != 0) {
                val v = root.findViewById<View>(id) ?: continue
                if (v.tag == HIDDEN_BY_SUPEREN_TAG) {
                    v.tag = null
                    v.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun openTvDock(fromFocus: View?) {
        val overlay = dockOverlay ?: return
        val pill = dockPill ?: return
        if (fromFocus != null && !isDescendantOf(fromFocus, overlay)) {
            lastContentFocusRef = WeakReference(fromFocus)
        }
        tvDockVisible = true
        focusedDockItemId = selectedItemId.takeIf { tabViews.containsKey(it) }
            ?: navItems.firstOrNull()?.id
            ?: -1

        overlay.visibility = View.VISIBLE
        overlay.bringToFront()
        applyAccentAndStyle()

        val d = pill.resources.displayMetrics.density
        pill.animate().cancel()
        pill.translationY = 26f * d
        pill.alpha = 0f
        pill.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(150L)
            .start()

        val targetTab = tabViews[focusedDockItemId]?.container ?: tabViews.values.firstOrNull()?.container
        targetTab?.requestFocus()
    }

    private fun closeTvDock(restoreFocus: Boolean) {
        if (!tvDockVisible && dockOverlay?.visibility != View.VISIBLE) return
        tvDockVisible = false
        val overlay = dockOverlay
        dockPill?.animate()?.cancel()
        overlay?.visibility = View.GONE
        applyAccentAndStyle()

        if (restoreFocus) {
            val prev = lastContentFocusRef?.get()?.takeIf { it.isAttachedToWindow && it.isShown && it.isFocusable }
            if (prev != null && prev.requestFocus()) {
                return
            }
            focusFirstInHost()
        }
    }

    private fun focusDockAdjacent(delta: Int) {
        if (navItems.isEmpty()) return
        val curIdx = navItems.indexOfFirst { it.id == focusedDockItemId }.let { if (it < 0) 0 else it }
        val nextIdx = (curIdx + delta).coerceIn(0, navItems.lastIndex)
        val nextId = navItems[nextIdx].id
        focusedDockItemId = nextId
        applyAccentAndStyle()
        tabViews[nextId]?.container?.requestFocus()
    }

    private fun activateFocusedDockTab(longPressed: Boolean) {
        val targetId = focusedDockItemId.takeIf { tabViews.containsKey(it) } ?: selectedItemId
        if (targetId == CENTER_ACTION_ID || targetId == WATCHLOG_ACTION_ID || targetId == SOURCE_PICKER_ID) {
            closeTvDock(restoreFocus = false)
            handleDockItemClick(targetId, longPressed = false)
            return
        }
        if (targetId == searchNavItemId && prefs.dockSmartActions && !longPressed) {
            closeTvDock(restoreFocus = false)
            if (openSingleProviderQuickSearch()) return
        }
        val sameTab = (targetId == selectedItemId)
        if (!sameTab) {
            lastContentFocusRef = null
            handleDockItemClick(targetId, longPressed = longPressed)
        } else if (longPressed && targetId == searchNavItemId) {
            handleDockItemClick(targetId, longPressed = true)
        }
        closeTvDock(restoreFocus = sameTab)
        if (!sameTab) {
            mainHandler.postDelayed({ focusFirstInHost() }, 180L)
        }
    }

    private fun focusFirstInHost() {
        val host = navHostRef?.get() as? ViewGroup ?: return
        if (host.hasFocus()) return
        val next = FocusFinder.getInstance().findNextFocus(host, null, View.FOCUS_DOWN)
            ?: FocusFinder.getInstance().findNextFocus(host, null, View.FOCUS_RIGHT)
        if (next != null) {
            next.requestFocus()
        } else {
            host.requestFocus()
        }
    }

    private fun applyTvFocusTint() {
        val accent = prefs.currentAccent()
        focusOutlineRef?.get()?.setColorFilter(accent.glowColor, PorterDuff.Mode.SRC_IN)
    }

    private fun applyAccentAndStyle() {
        applyTvFocusTint()
        val pill = dockPill ?: return
        val ctx = pill.context
        val d = ctx.resources.displayMetrics.density
        val scale = prefs.currentScale().factor
        val tv = isTvMode(ctx)
        fun sdp(v: Float): Float = v * d * scale
        fun dp(v: Float): Int = (v * d).toInt()

        val accent = prefs.currentAccent()
        val bgPreset = prefs.currentOpacity()

        pill.background = GradientDrawable().apply {
            setColor(bgPreset.bgColor)
            cornerRadius = sdp(30f)
            setStroke(dp(1.5f).coerceAtLeast(1), (accent.color and 0x00FFFFFF) or 0xAA000000.toInt())
        }

        tabViews.forEach { (id, holder) ->
            val isActionItem = (id == CENTER_ACTION_ID || id == WATCHLOG_ACTION_ID || id == SOURCE_PICKER_ID)
            val isSelected = !isActionItem && (id == selectedItemId)
            val isTvFocused = tv && tvDockVisible && (id == focusedDockItemId)

            val normalBg = GradientDrawable().apply {
                cornerRadius = sdp(22f)
                when {
                    isTvFocused -> {
                        setColor(accent.glowColor)
                        setStroke(dp(2f).coerceAtLeast(2), Color.WHITE)
                    }
                    isSelected -> {
                        setColor(if (tv && tvDockVisible) (accent.color and 0x00FFFFFF) or 0x66000000 else accent.color)
                    }
                    else -> setColor(Color.TRANSPARENT)
                }
            }
            val pressedBg = GradientDrawable().apply {
                cornerRadius = sdp(22f)
                setColor(if (isSelected || isTvFocused) accent.glowColor else 0x44FFFFFF)
                setStroke(dp(2f).coerceAtLeast(2), Color.WHITE)
            }
            holder.container.background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), pressedBg)
                addState(intArrayOf(android.R.attr.state_pressed), pressedBg)
                addState(intArrayOf(), normalBg)
            }

            val showTitle = if (tv && tvDockVisible) (isTvFocused || isSelected) else isSelected
            val fgColor = if (isSelected || isTvFocused) Color.WHITE else 0xFFD0D9EC.toInt()
            holder.icon.setColorFilter(fgColor, PorterDuff.Mode.SRC_IN)
            holder.title.setTextColor(fgColor)
            holder.title.visibility = if (showTitle) View.VISIBLE else View.GONE
        }
    }

    private fun zeroHostStartMargin(hostView: View?) {
        val v = hostView ?: return
        val lp = v.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if (lp.marginStart != 0) {
            if (origHostMarginStart == null && lp.marginStart > 0) {
                origHostMarginStart = lp.marginStart
            }
            lp.marginStart = 0
            v.layoutParams = lp
        }
    }

    private fun enforceState(allowAttach: Boolean = true) {
        if (unloaded || !prefs.enabled) return
        val act = currentActivity() ?: return
        if (!act.javaClass.name.contains("MainActivity")) return

        val content = act.findViewById<ViewGroup>(android.R.id.content) ?: return
        val overlay = dockOverlay
        if (allowAttach && !isAttaching && (overlay == null || overlay.parent !== content || dockHost !== content)) {
            ensureAttached(act)
        }

        hideHomeSourceFabIfNeeded(act)

        val fullscreen = isFullscreenActive(act)
        val rail = navRailRef?.get()
        val bottom = navBottomRef?.get()
        val navHost = navHostRef?.get()

        if (rail != null && rail.visibility != View.GONE) rail.visibility = View.GONE
        if (bottom != null && bottom.visibility != View.GONE) bottom.visibility = View.GONE
        if (!fullscreen) {
            zeroHostStartMargin(navHost)
        }

        applyTvFocusTint()

        val primaryNav = (if (act.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) rail else bottom)
            ?: rail
            ?: bottom
        val liveSelected = readSelectedItemId(primaryNav)
        if (liveSelected != null && liveSelected != selectedItemId && tabViews.containsKey(liveSelected)) {
            selectedItemId = liveSelected
            if (!tvDockVisible) focusedDockItemId = liveSelected
            applyAccentAndStyle()
        }

        val currentOverlay = dockOverlay ?: return
        if (isTvMode(act)) {
            if (fullscreen && tvDockVisible) {
                closeTvDock(restoreFocus = false)
            }
            val showTv = !fullscreen && tvDockVisible
            currentOverlay.visibility = if (showTv) View.VISIBLE else View.GONE
            if (showTv && content.indexOfChild(currentOverlay) != content.childCount - 1) {
                currentOverlay.bringToFront()
            }
        } else {
            val showTablet = !fullscreen
            currentOverlay.visibility = if (showTablet) View.VISIBLE else View.GONE
            if (showTablet && content.indexOfChild(currentOverlay) != content.childCount - 1) {
                currentOverlay.bringToFront()
            }
        }
    }

    private fun isFullscreenActive(activity: FragmentActivity): Boolean {
        return hasVisibleFullscreenFragment(activity.supportFragmentManager)
    }

    private fun hasVisibleFullscreenFragment(fm: FragmentManager): Boolean {
        val list = try { fm.fragments } catch (_: Throwable) { return false }
        for (f in list) {
            if (f == null || !f.isAdded || f.isHidden) continue
            if (f is DialogFragment) continue
            val v = f.view
            if (v != null && v.visibility == View.VISIBLE && v.isShown) {
                val simple = f.javaClass.simpleName
                if (f is AbstractPlayerFragment<*> ||
                    simple.startsWith("ResultFragment") ||
                    simple.startsWith("ResultTrailer") ||
                    simple == "QuickSearchFragment" ||
                    simple == "WebviewFragment" ||
                    simple.startsWith("SetupFragment") ||
                    simple == "EasterEggMonkeFragment"
                ) {
                    return true
                }
            }
            val childFm = try { f.childFragmentManager } catch (_: Throwable) { null }
            if (childFm != null && hasVisibleFullscreenFragment(childFm)) {
                return true
            }
        }
        return false
    }

    private fun isRootTabActive(activity: FragmentActivity): Boolean {
        val visibleNames = ArrayList<String>()
        collectVisibleFragmentNames(activity.supportFragmentManager, visibleNames)
        if (visibleNames.isEmpty()) return false
        var hasRoot = false
        for (simple in visibleNames) {
            if (simple == "NavHostFragment") continue
            val isRoot = simple == "HomeFragment" ||
                simple == "HomeFragment2" ||
                simple == "SearchFragment" ||
                simple == "LibraryFragment" ||
                simple == "DownloadFragment" ||
                simple == "SettingsFragment" ||
                simple == "SettingsFragment2"
            if (isRoot) {
                hasRoot = true
            } else {
                return false
            }
        }
        return hasRoot
    }

    private fun collectVisibleFragmentNames(fm: FragmentManager, out: MutableList<String>) {
        val list = try { fm.fragments } catch (_: Throwable) { return }
        for (f in list) {
            if (f == null || !f.isAdded || f.isHidden || f is DialogFragment) continue
            val v = f.view
            if (v != null && v.visibility == View.VISIBLE && v.isShown) {
                out.add(f.javaClass.simpleName)
            }
            val childFm = try { f.childFragmentManager } catch (_: Throwable) { null }
            if (childFm != null) {
                collectVisibleFragmentNames(childFm, out)
            }
        }
    }

    private fun restoreNativeNav() {
        navRailRef?.get()?.let {
            it.removeOnLayoutChangeListener(railVisibilityGuard)
            it.visibility = origRailVisibility ?: View.VISIBLE
        }
        navBottomRef?.get()?.let {
            it.visibility = origBottomVisibility ?: View.GONE
        }
        navHostRef?.get()?.let { host ->
            host.removeOnLayoutChangeListener(hostLayoutGuard)
            val orig = origHostMarginStart
            if (orig != null) {
                val lp = host.layoutParams as? ViewGroup.MarginLayoutParams
                if (lp != null) {
                    lp.marginStart = orig
                    host.layoutParams = lp
                }
            }
        }
        focusOutlineRef?.get()?.clearColorFilter()
    }

    private fun detachDock() {
        val overlay = dockOverlay
        val host = dockHost
        if (overlay != null && host != null) {
            try { host.removeView(overlay) } catch (_: Throwable) {}
        }
        dockOverlay = null
        dockHost = null
        dockPill = null
        tabViews.clear()
        builtSignature = ""
        tvDockVisible = false
    }

    private fun isDescendantOf(view: View?, ancestor: ViewGroup?): Boolean {
        if (view == null || ancestor == null) return false
        var cur: Any? = view
        while (cur is View) {
            if (cur === ancestor) return true
            cur = cur.parent
        }
        return false
    }

    private fun canAncestorScroll(view: View, stopAt: ViewGroup, horizontal: Boolean, dir: Int): Boolean {
        var cur: Any? = view
        while (cur is View && cur !== stopAt) {
            val scrolled = if (horizontal) cur.canScrollHorizontally(dir) else cur.canScrollVertically(dir)
            if (scrolled) return true
            cur = cur.parent
        }
        return false
    }

    @SuppressLint("NewApi")
    private inner class DockWindowCallback(
        val base: Window.Callback,
        private val activity: FragmentActivity
    ) : Window.Callback by base {

        private var consumedKeyUpCode: Int = -1
        private var okTriggeredLongPress: Boolean = false

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (unloaded || !prefs.enabled || !isTvMode(activity)) {
                return base.dispatchKeyEvent(event)
            }
            if (isFullscreenActive(activity)) {
                if (tvDockVisible) closeTvDock(restoreFocus = false)
                return base.dispatchKeyEvent(event)
            }

            if (dockOverlay == null || dockOverlay?.isAttachedToWindow != true) {
                ensureAttached(activity)
            }
            if (navItems.isEmpty()) {
                return base.dispatchKeyEvent(event)
            }

            val keyCode = event.keyCode
            val action = event.action

            if (action == KeyEvent.ACTION_UP && keyCode == consumedKeyUpCode) {
                consumedKeyUpCode = -1
                return true
            }

            // 1. DOCK IS CURRENTLY OPEN ON TV
            if (tvDockVisible) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (action == KeyEvent.ACTION_DOWN) focusDockAdjacent(-1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (action == KeyEvent.ACTION_DOWN) focusDockAdjacent(+1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (action == KeyEvent.ACTION_DOWN) {
                            consumedKeyUpCode = keyCode
                            closeTvDock(restoreFocus = true)
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (action == KeyEvent.ACTION_DOWN) {
                            if (event.repeatCount == 0) {
                                okTriggeredLongPress = false
                            } else if (event.repeatCount >= 1 && !okTriggeredLongPress && focusedDockItemId == searchNavItemId && prefs.dockSmartActions) {
                                okTriggeredLongPress = true
                                activateFocusedDockTab(longPressed = true)
                            }
                        } else if (action == KeyEvent.ACTION_UP) {
                            if (!okTriggeredLongPress) {
                                activateFocusedDockTab(longPressed = false)
                            }
                            okTriggeredLongPress = false
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_BACK,
                    KeyEvent.KEYCODE_ESCAPE -> {
                        val res = base.dispatchKeyEvent(event)
                        if (action == KeyEvent.ACTION_UP) {
                            mainHandler.post { closeTvDock(restoreFocus = false) }
                        }
                        return res
                    }
                }
                return base.dispatchKeyEvent(event)
            }

            // 2. DOCK IS HIDDEN ON TV
            if (action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val focused = activity.currentFocus
                val host = navHostRef?.get() as? ViewGroup

                when (keyCode) {
                    KeyEvent.KEYCODE_BACK -> {
                        if (focused !is EditText && isRootTabActive(activity)) {
                            consumedKeyUpCode = keyCode
                            openTvDock(focused)
                            return true
                        }
                    }

                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (focused is EditText && focused.selectionStart > 0) {
                            return base.dispatchKeyEvent(event)
                        }
                        if (focused is AbsSeekBar) {
                            return base.dispatchKeyEvent(event)
                        }
                        if (focused == null) {
                            consumedKeyUpCode = keyCode
                            openTvDock(null)
                            return true
                        }
                        val handledByApp = base.dispatchKeyEvent(event)
                        if (handledByApp || activity.currentFocus !== focused) {
                            return handledByApp
                        }
                        if (host != null && isDescendantOf(focused, host)) {
                            val nextLeft = try {
                                focused.focusSearch(View.FOCUS_LEFT)
                            } catch (_: Throwable) {
                                null
                            }
                            val hasValidLeft = nextLeft != null &&
                                nextLeft !== focused &&
                                nextLeft.isShown &&
                                isDescendantOf(nextLeft, host)
                            if (!hasValidLeft && !canAncestorScroll(focused, host, horizontal = true, dir = -1)) {
                                consumedKeyUpCode = keyCode
                                openTvDock(focused)
                                return true
                            }
                        }
                        return false
                    }
                }
            }

            return base.dispatchKeyEvent(event)
        }
    }

    private fun extractMenuItems(navView: View, context: Context): List<DockItem> {
        return try {
            val tv = isTvMode(context)
            val getMenu = navView.javaClass.getMethod("getMenu")
            val menu = getMenu.invoke(navView) as? Menu ?: return emptyList()
            val list = ArrayList<DockItem>()
            for (i in 0 until menu.size()) {
                val mi = menu.getItem(i)
                if (mi.isVisible) {
                    val titleStr = mi.title?.toString().orEmpty()
                    val titleLower = titleStr.lowercase(Locale.ROOT)
                    val entryName = try {
                        context.resources.getResourceEntryName(mi.itemId).lowercase(Locale.ROOT)
                    } catch (_: Throwable) { "" }

                    // Remove Library tab on BOTH Tablet and TV
                    val isLibrary = entryName.contains("library") ||
                        titleLower.contains("kütüphane") ||
                        titleLower.contains("library")
                    if (isLibrary) continue

                    // Remove Downloads tab on TV (keep on Tablet)
                    val isDownloads = entryName.contains("download") ||
                        titleLower.contains("indir") ||
                        titleLower.contains("download")
                    if (tv && isDownloads) continue

                    val isSearch = entryName.contains("search") ||
                        titleLower.contains("ara") ||
                        titleLower.contains("search")

                    val iconDrawable = if (isSearch) makeSearchDrawable() else mi.icon
                    list.add(DockItem(mi.itemId, titleStr, iconDrawable, isSearch))
                }
            }
            list
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun readSelectedItemId(navView: View?): Int? {
        if (navView == null) return null
        return try {
            val m = navView.javaClass.getMethod("getSelectedItemId")
            m.invoke(navView) as? Int
        } catch (_: Throwable) {
            null
        }
    }

    private fun findViewByEntryName(root: View, entryName: String): View? {
        if (root.id != View.NO_ID) {
            try {
                if (root.resources.getResourceEntryName(root.id) == entryName) return root
            } catch (_: Throwable) {
            }
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findViewByEntryName(root.getChildAt(i), entryName)
                if (found != null) return found
            }
        }
        return null
    }

    private val activityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            (activity as? FragmentActivity)?.let { attachToActivity(it) }
        }
        override fun onActivityStarted(activity: Activity) {
            (activity as? FragmentActivity)?.let { attachToActivity(it) }
        }
        override fun onActivityResumed(activity: Activity) {
            (activity as? FragmentActivity)?.let {
                attachToActivity(it)
                mainHandler.post { enforceState() }
            }
        }
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            (activity as? FragmentActivity)?.let { unwrapWindowCallback(it) }
            if (currentActivityRef?.get() === activity) currentActivityRef = null
        }
    }

    private val fragmentCallbacks = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
            if (!unloaded) mainHandler.post { enforceState() }
        }
        override fun onFragmentPaused(fm: FragmentManager, f: Fragment) {
            if (!unloaded) mainHandler.post { enforceState() }
        }
        override fun onFragmentStopped(fm: FragmentManager, f: Fragment) {
            if (!unloaded) mainHandler.post { enforceState() }
        }
        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            if (!unloaded) mainHandler.post { enforceState() }
        }
    }

    private data class DockItem(val id: Int, val title: String, val icon: Drawable?, val isSearch: Boolean = false)
    private data class TabViewHolder(val container: LinearLayout, val icon: ImageView, val title: TextView)

    private fun readBridgeAction(propKey: String, defaultTitle: String): Pair<String, Runnable>? {
        val raw = System.getProperties()[propKey] as? Map<*, *> ?: return null
        val title = (raw["title"] as? String)?.takeIf { it.isNotBlank() } ?: defaultTitle
        val action = raw["action"] as? Runnable ?: return null
        return title to action
    }

    private fun makeSearchDrawable(): Drawable {
        return object : Drawable() {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                color = Color.WHITE
            }

            override fun draw(canvas: Canvas) {
                val b = bounds
                val w = b.width().toFloat()
                val h = b.height().toFloat()
                paint.strokeWidth = (w * 0.115f).coerceAtLeast(2.2f)
                // Full-size lens + crisp handle matching the outer bounds of Home / Globe / Dice icons
                val cx = b.left + w * 0.43f
                val cy = b.top + h * 0.43f
                val r = w * 0.28f
                canvas.drawCircle(cx, cy, r, paint)
                val startOffset = r * 0.72f
                canvas.drawLine(
                    cx + startOffset,
                    cy + startOffset,
                    b.left + w * 0.86f,
                    b.top + h * 0.86f,
                    paint
                )
            }

            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun makeGlobeSourceDrawable(): Drawable {
        return object : Drawable() {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.WHITE
            }

            override fun draw(canvas: Canvas) {
                val b = bounds
                val w = b.width().toFloat()
                val cx = b.exactCenterX()
                val cy = b.exactCenterY()
                val r = w * 0.38f
                paint.strokeWidth = (w * 0.095f).coerceAtLeast(2f)
                canvas.drawCircle(cx, cy, r, paint)
                canvas.drawOval(RectF(cx - r * 0.52f, cy - r, cx + r * 0.52f, cy + r), paint)
                canvas.drawLine(cx - r, cy, cx + r, cy, paint)
            }

            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun makeWatchLogDrawable(): Drawable {
        return object : Drawable() {
            private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.WHITE
            }

            override fun draw(canvas: Canvas) {
                val b = bounds
                val w = b.width().toFloat()
                val h = b.height().toFloat()
                val barW = w * 0.18f
                val gap = w * 0.09f
                val totalW = barW * 3 + gap * 2
                val startX = b.left + (w - totalW) / 2f
                val bottomY = b.bottom - h * 0.14f
                val radius = barW * 0.35f

                val heights = floatArrayOf(h * 0.36f, h * 0.58f, h * 0.76f)
                for (i in 0..2) {
                    val left = startX + i * (barW + gap)
                    val top = bottomY - heights[i]
                    canvas.drawRoundRect(RectF(left, top, left + barW, bottomY), radius, radius, fillPaint)
                }
            }

            override fun setAlpha(alpha: Int) { fillPaint.alpha = alpha }
            override fun setColorFilter(colorFilter: ColorFilter?) { fillPaint.colorFilter = colorFilter }
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun makeDiceDrawable(): Drawable {
        return object : Drawable() {
            private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.WHITE
            }
            private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.WHITE
            }

            override fun draw(canvas: Canvas) {
                val b = bounds
                val w = b.width().toFloat()
                val h = b.height().toFloat()
                val pad = w * 0.12f
                strokePaint.strokeWidth = (w * 0.10f).coerceAtLeast(2f)
                val rect = RectF(b.left + pad, b.top + pad, b.right - pad, b.bottom - pad)
                canvas.drawRoundRect(rect, w * 0.22f, h * 0.22f, strokePaint)
                val r = (w * 0.085f).coerceAtLeast(1.8f)
                val cx = b.exactCenterX()
                val cy = b.exactCenterY()
                val off = w * 0.20f
                canvas.drawCircle(cx, cy, r, dotPaint)
                canvas.drawCircle(cx - off, cy - off, r, dotPaint)
                canvas.drawCircle(cx + off, cy - off, r, dotPaint)
                canvas.drawCircle(cx - off, cy + off, r, dotPaint)
                canvas.drawCircle(cx + off, cy + off, r, dotPaint)
            }

            override fun setAlpha(alpha: Int) {
                strokePaint.alpha = alpha
                dotPaint.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                strokePaint.colorFilter = colorFilter
                dotPaint.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    companion object {
        private const val TAG = "SupErenTema"
        private const val CENTER_ACTION_ID = -4616
        private const val SOURCE_PICKER_ID = -4617
        private const val WATCHLOG_ACTION_ID = -4618
        private const val HIDDEN_BY_SUPEREN_TAG = "hidden_by_superen_dock"
        private const val PROP_CENTER_ACTION = "superen.dock.center_action"
        private const val PROP_WATCHLOG_ACTION = "superen.dock.watchlog_action"
        private const val PROP_DOCK_REFRESH = "superen.dock.refresh"
        private const val PROP_DOCK_ACTIVE = "superen.dock.active"
    }
}
