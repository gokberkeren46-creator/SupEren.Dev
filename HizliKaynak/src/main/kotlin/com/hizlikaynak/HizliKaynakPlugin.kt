package com.hizlikaynak

import android.app.Activity
import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.ActionMode
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.SearchEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.lang.ref.WeakReference
import java.util.WeakHashMap

@CloudstreamPlugin
class HizliKaynakPlugin : Plugin() {

    companion object {
        private const val TAG = "HizliKaynak"
        private const val LONG_PRESS_MS = 450L
        private const val OSD_DURATION_MS = 2500L
        private const val OSD_TAG = "hizlikaynak_osd_banner"
    }

    private var appRef: Application? = null
    private var lifecycleCallbacks: Application.ActivityLifecycleCallbacks? = null
    private val wrappedActivities = WeakHashMap<Activity, KeyInterceptorCallback>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var osdHideRunnable: Runnable? = null

    override fun load(context: Context) {
        if (!isTvDevice(context)) {
            Log.d(TAG, "TV cihazı değil, HizliKaynak devre dışı bırakıldı.")
            return
        }

        val app = context.applicationContext as? Application
        appRef = app

        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is FragmentActivity) attachToActivity(activity)
            }

            override fun onActivityStarted(activity: Activity) {
                if (activity is FragmentActivity) attachToActivity(activity)
            }

            override fun onActivityResumed(activity: Activity) {
                if (activity is FragmentActivity) attachToActivity(activity)
            }

            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {
                detachFromActivity(activity)
            }
        }

        lifecycleCallbacks = callbacks
        app?.registerActivityLifecycleCallbacks(callbacks)

        // Eklenti kurulduğu anda yeniden başlatmaya gerek kalmadan aktif Activity'ye bağlan
        mainHandler.post {
            try {
                val current = CommonActivity.activity
                if (current is FragmentActivity) {
                    attachToActivity(current)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "CommonActivity.activity erişim hatası: ${t.message}")
            }
        }
    }

    override fun beforeUnload() {
        try {
            lifecycleCallbacks?.let { cb ->
                appRef?.unregisterActivityLifecycleCallbacks(cb)
            }
            lifecycleCallbacks = null
            val activities = wrappedActivities.keys.toList()
            for (act in activities) {
                detachFromActivity(act)
            }
            wrappedActivities.clear()
            osdHideRunnable?.let { mainHandler.removeCallbacks(it) }
            osdHideRunnable = null
        } catch (t: Throwable) {
            Log.w(TAG, "beforeUnload hatası: ${t.message}")
        }
        super.beforeUnload()
    }

    private fun isTvDevice(context: Context): Boolean {
        return try {
            val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            if (uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) {
                return true
            }
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        } catch (_: Throwable) {
            false
        }
    }

    private fun attachToActivity(activity: FragmentActivity) {
        try {
            val window = activity.window ?: return
            val currentCallback = window.callback ?: return
            if (currentCallback is KeyInterceptorCallback) return

            val wrapper = KeyInterceptorCallback(WeakReference(activity), currentCallback)
            window.callback = wrapper
            wrappedActivities[activity] = wrapper
        } catch (t: Throwable) {
            Log.w(TAG, "Window.Callback bağlanamadı: ${t.message}")
        }
    }

    private fun detachFromActivity(activity: Activity) {
        try {
            val wrapper = wrappedActivities.remove(activity) ?: return
            wrapper.cancelPending()
            val window = activity.window
            if (window != null && window.callback === wrapper) {
                window.callback = wrapper.delegate
            }
            removeOsd(activity)
        } catch (t: Throwable) {
            Log.w(TAG, "Window.Callback ayrılamadı: ${t.message}")
        }
    }

    private fun findActiveGeneratorPlayer(activity: FragmentActivity): GeneratorPlayer? {
        return try {
            findInFragmentManager(activity.supportFragmentManager)
        } catch (_: Throwable) {
            null
        }
    }

    private fun findInFragmentManager(fm: FragmentManager): GeneratorPlayer? {
        for (fragment: Fragment in fm.fragments) {
            if (fragment is GeneratorPlayer && fragment.isAdded && fragment.isVisible && fragment.view != null) {
                return fragment
            }
            if (fragment.isAdded) {
                val nested = findInFragmentManager(fragment.childFragmentManager)
                if (nested != null) return nested
            }
        }
        return null
    }

    @Suppress("UNCHECKED_CAST")
    private fun switchSource(activity: FragmentActivity, player: GeneratorPlayer, delta: Int) {
        try {
            val viewModelField = GeneratorPlayer::class.java.getDeclaredField("viewModel").apply {
                isAccessible = true
            }
            val viewModel = viewModelField.get(player) as? PlayerGeneratorViewModel
            if (viewModel == null) {
                showOsd(activity, "ℹ️ Kaynak listesi henüz hazır değil")
                return
            }

            val rawSet = viewModel.currentLinks.value?.value
            if (rawSet.isNullOrEmpty()) {
                showOsd(activity, "ℹ️ Kaynak bulunamadı")
                return
            }

            val validLinks = rawSet
                .filter { it.first != null || it.second != null }
                .sortedWith(
                    compareByDescending<Pair<ExtractorLink?, ExtractorUri?>> { it.first?.quality ?: 0 }
                        .thenBy { (it.first?.name ?: it.second?.name ?: "").lowercase() }
                        .thenBy { it.first?.url ?: it.second?.uri?.toString() ?: "" }
                )

            if (validLinks.size <= 1) {
                showOsd(activity, "ℹ️ Başka kaynak yok (${validLinks.size}/${validLinks.size})")
                return
            }

            val selectedField = GeneratorPlayer::class.java.getDeclaredField("currentSelectedLink").apply {
                isAccessible = true
            }
            val currentSelected = selectedField.get(player) as? Pair<ExtractorLink?, ExtractorUri?>

            val currentIndex = if (currentSelected == null) {
                -1
            } else {
                validLinks.indexOfFirst { pair ->
                    pair == currentSelected ||
                        (currentSelected.first != null && pair.first?.url == currentSelected.first?.url && pair.first?.name == currentSelected.first?.name) ||
                        (currentSelected.second != null && pair.second?.uri == currentSelected.second?.uri)
                }
            }

            val nextIndex = if (currentIndex < 0) {
                if (delta >= 0) 0 else validLinks.size - 1
            } else {
                (currentIndex + delta + validLinks.size) % validLinks.size
            }

            val targetPair = validLinks[nextIndex]

            val loadLinkMethod = GeneratorPlayer::class.java.getDeclaredMethod(
                "loadLink",
                Pair::class.java,
                Boolean::class.javaPrimitiveType
            ).apply {
                isAccessible = true
            }
            loadLinkMethod.invoke(player, targetPair, true)

            val label = buildSourceLabel(targetPair)
            showOsd(activity, "🔄 Kaynak ${nextIndex + 1}/${validLinks.size} • $label")
        } catch (t: Throwable) {
            Log.e(TAG, "Kaynak değiştirme hatası: ${t.message}", t)
            showOsd(activity, "⚠️ Kaynak değiştirilemedi")
        }
    }

    private fun buildSourceLabel(pair: Pair<ExtractorLink?, ExtractorUri?>): String {
        val ext = pair.first
        val uri = pair.second
        val baseName = when {
            !ext?.name.isNullOrBlank() -> ext!!.name.trim()
            !ext?.source.isNullOrBlank() -> ext!!.source.trim()
            !uri?.name.isNullOrBlank() -> uri!!.name.trim()
            else -> "Kaynak"
        }
        val quality = ext?.quality ?: 0
        val qualityTag = if (quality > 0 && !baseName.contains("${quality}p", ignoreCase = true)) {
            " (${quality}p)"
        } else {
            ""
        }
        val combined = "$baseName$qualityTag"
        return if (combined.length > 42) combined.take(39) + "…" else combined
    }

    private fun showOsd(activity: Activity, message: String) {
        mainHandler.post {
            try {
                val decor = activity.window?.decorView as? FrameLayout ?: return@post
                osdHideRunnable?.let { mainHandler.removeCallbacks(it) }

                var banner = decor.findViewWithTag<TextView>(OSD_TAG)
                if (banner == null) {
                    val density = activity.resources.displayMetrics.density
                    val padH = (20 * density).toInt()
                    val padV = (10 * density).toInt()
                    val topMargin = (36 * density).toInt()
                    val radius = 24f * density

                    val bg = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = radius
                        setColor(Color.parseColor("#E6141824"))
                        setStroke((1.5f * density).toInt(), Color.parseColor("#9938BDF8"))
                    }

                    banner = TextView(activity).apply {
                        tag = OSD_TAG
                        background = bg
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                        setPadding(padH, padV, padH, padV)
                        elevation = 20f * density
                        isFocusable = false
                        isFocusableInTouchMode = false
                        isClickable = false
                        alpha = 0f
                    }

                    val lp = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    ).apply {
                        this.topMargin = topMargin
                    }
                    decor.addView(banner, lp)
                }

                banner.text = message
                banner.visibility = View.VISIBLE
                banner.animate().cancel()
                banner.animate().alpha(1f).setDuration(140L).start()

                val hideTask = Runnable {
                    banner.animate()
                        .alpha(0f)
                        .setDuration(220L)
                        .withEndAction { banner.visibility = View.GONE }
                        .start()
                }
                osdHideRunnable = hideTask
                mainHandler.postDelayed(hideTask, OSD_DURATION_MS)
            } catch (t: Throwable) {
                Log.w(TAG, "OSD gösterilemedi: ${t.message}")
            }
        }
    }

    private fun removeOsd(activity: Activity) {
        mainHandler.post {
            try {
                val decor = activity.window?.decorView as? FrameLayout ?: return@post
                val banner = decor.findViewWithTag<View>(OSD_TAG) ?: return@post
                decor.removeView(banner)
            } catch (_: Throwable) {
            }
        }
    }

    private inner class KeyInterceptorCallback(
        private val activityRef: WeakReference<FragmentActivity>,
        val delegate: Window.Callback
    ) : Window.Callback {

        private var activeKeyCode: Int = -1
        private var longPressFired: Boolean = false
        private var pendingRunnable: Runnable? = null

        fun cancelPending() {
            pendingRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingRunnable = null
            activeKeyCode = -1
            longPressFired = false
        }

        override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
            if (event != null &&
                (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN || event.keyCode == KeyEvent.KEYCODE_DPAD_UP)
            ) {
                val activity = activityRef.get()
                val player = if (activity != null) findActiveGeneratorPlayer(activity) else null

                if (activity != null && player != null) {
                    val keyCode = event.keyCode
                    when (event.action) {
                        KeyEvent.ACTION_DOWN -> {
                            if (event.repeatCount == 0) {
                                cancelPending()
                                activeKeyCode = keyCode
                                longPressFired = false
                                val delta = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) +1 else -1
                                val runnable = Runnable {
                                    if (activeKeyCode == keyCode && !longPressFired) {
                                        longPressFired = true
                                        val act = activityRef.get() ?: return@Runnable
                                        val p = findActiveGeneratorPlayer(act) ?: return@Runnable
                                        switchSource(act, p, delta)
                                    }
                                }
                                pendingRunnable = runnable
                                mainHandler.postDelayed(runnable, LONG_PRESS_MS)
                                // Kısa basışta 0 ms gecikme için normal akışa izin ver
                                return delegate.dispatchKeyEvent(event)
                            } else if (activeKeyCode == keyCode) {
                                if (!longPressFired && (event.eventTime - event.downTime) >= LONG_PRESS_MS) {
                                    pendingRunnable?.let { mainHandler.removeCallbacks(it) }
                                    pendingRunnable = null
                                    longPressFired = true
                                    val delta = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) +1 else -1
                                    switchSource(activity, player, delta)
                                }
                                // Uzun basış sırasında tekrar eden key-repeat olaylarını yut
                                return true
                            }
                        }

                        KeyEvent.ACTION_UP -> {
                            if (activeKeyCode == keyCode) {
                                val wasFired = longPressFired
                                cancelPending()
                                if (wasFired) return true
                            }
                        }
                    }
                } else {
                    cancelPending()
                }
            }
            return delegate.dispatchKeyEvent(event)
        }

        override fun dispatchKeyShortcutEvent(event: KeyEvent?): Boolean = delegate.dispatchKeyShortcutEvent(event)
        override fun dispatchTouchEvent(event: MotionEvent?): Boolean = delegate.dispatchTouchEvent(event)
        override fun dispatchTrackballEvent(event: MotionEvent?): Boolean = delegate.dispatchTrackballEvent(event)
        override fun dispatchGenericMotionEvent(event: MotionEvent?): Boolean = delegate.dispatchGenericMotionEvent(event)
        override fun dispatchPopulateAccessibilityEvent(event: AccessibilityEvent?): Boolean = delegate.dispatchPopulateAccessibilityEvent(event)
        override fun onCreatePanelView(featureId: Int): View? = delegate.onCreatePanelView(featureId)
        override fun onCreatePanelMenu(featureId: Int, menu: Menu): Boolean = delegate.onCreatePanelMenu(featureId, menu)
        override fun onPreparePanel(featureId: Int, view: View?, menu: Menu): Boolean = delegate.onPreparePanel(featureId, view, menu)
        override fun onMenuOpened(featureId: Int, menu: Menu): Boolean = delegate.onMenuOpened(featureId, menu)
        override fun onMenuItemSelected(featureId: Int, item: MenuItem): Boolean = delegate.onMenuItemSelected(featureId, item)
        override fun onWindowAttributesChanged(attrs: WindowManager.LayoutParams?) = delegate.onWindowAttributesChanged(attrs)
        override fun onContentChanged() = delegate.onContentChanged()
        override fun onWindowFocusChanged(hasFocus: Boolean) {
            if (!hasFocus) cancelPending()
            delegate.onWindowFocusChanged(hasFocus)
        }
        override fun onAttachedToWindow() = delegate.onAttachedToWindow()
        override fun onDetachedFromWindow() {
            cancelPending()
            delegate.onDetachedFromWindow()
        }
        override fun onPanelClosed(featureId: Int, menu: Menu) = delegate.onPanelClosed(featureId, menu)
        override fun onSearchRequested(): Boolean = delegate.onSearchRequested()
        override fun onSearchRequested(searchEvent: SearchEvent?): Boolean = delegate.onSearchRequested(searchEvent)
        override fun onWindowStartingActionMode(callback: ActionMode.Callback?): ActionMode? = delegate.onWindowStartingActionMode(callback)
        override fun onWindowStartingActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? = delegate.onWindowStartingActionMode(callback, type)
        override fun onActionModeStarted(mode: ActionMode?) = delegate.onActionModeStarted(mode)
        override fun onActionModeFinished(mode: ActionMode?) = delegate.onActionModeFinished(mode)
    }
}
