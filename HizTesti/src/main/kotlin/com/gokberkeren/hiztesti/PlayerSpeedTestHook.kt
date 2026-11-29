package com.gokberkeren.hiztesti

import android.app.Activity
import android.app.Application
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
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import com.lagradost.cloudstream3.ui.player.AbstractPlayerFragment
import com.lagradost.cloudstream3.utils.ExtractorLink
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
 * Adds a "⚡ Hız Testi" button inside CloudStream's `bottom_player_bar` so the user
 * can benchmark all available mirror links on demand and switch directly to the fastest one.
 */
class PlayerSpeedTestHook(private val engine: SpeedProbeEngine) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val registeredActivities = Collections.newSetFromMap(WeakHashMap<FragmentActivity, Boolean>())

    private var registeredApp: Application? = null
    private var currentActivityRef: WeakReference<FragmentActivity>? = null
    private var activeFragmentRef: WeakReference<AbstractPlayerFragment<*>>? = null
    private var barBtnRef: WeakReference<TextView>? = null
    private var monitorJob: Job? = null

    fun register(application: Application, initialActivity: Activity?) {
        registeredApp = application
        application.registerActivityLifecycleCallbacks(activityCallbacks)
        (initialActivity as? FragmentActivity)?.let { attachToActivity(it) }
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
        detachButton()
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

    private fun attachToPlayer(fragment: AbstractPlayerFragment<*>) {
        if (activeFragmentRef?.get() === fragment && monitorJob?.isActive == true) return
        detachButton()
        activeFragmentRef = WeakReference(fragment)

        monitorJob = scope.launch {
            while (isActive && fragment.isAdded) {
                ensureBottomBarButton(fragment)
                delay(1_200L)
            }
        }
    }

    private fun ensureBottomBarButton(fragment: AbstractPlayerFragment<*>) {
        val root = fragment.view as? ViewGroup ?: return
        val ctx = root.context
        val barId = ctx.resources.getIdentifier("bottom_player_bar", "id", ctx.packageName)
        if (barId == 0) return
        val bottomBar = root.findViewById<ViewGroup>(barId) ?: return

        val existing = bottomBar.findViewWithTag<TextView>(BTN_TAG)
        if (existing != null) {
            barBtnRef = WeakReference(existing)
            return
        }

        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()

        val normalBg = GradientDrawable().apply {
            setColor(0x33FFFFFF)
            cornerRadius = dp(20).toFloat()
        }
        val focusedBg = GradientDrawable().apply {
            setColor(0xFF6366F1.toInt())
            cornerRadius = dp(20).toFloat()
            setStroke(dp(2), Color.WHITE)
        }

        val btn = TextView(ctx).apply {
            tag = BTN_TAG
            id = View.generateViewId()
            text = "⚡ Hız Testi"
            textSize = 13f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focusedBg)
                addState(intArrayOf(android.R.attr.state_pressed), focusedBg)
                addState(intArrayOf(), normalBg)
            }
            isClickable = true
            isFocusable = true
            isFocusableInTouchMode = false
            setOnClickListener { onSpeedTestClicked(fragment) }
        }

        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = dp(8)
            gravity = Gravity.CENTER_VERTICAL
        }

        // Insert before Birlikteİzleyelim's emoji button if present, else at end
        val emojiBtnIdx = (0 until bottomBar.childCount).firstOrNull { idx ->
            bottomBar.getChildAt(idx)?.tag == "birlikte_tv_emoji_btn"
        }
        if (emojiBtnIdx != null) {
            bottomBar.addView(btn, emojiBtnIdx, lp)
        } else {
            bottomBar.addView(btn, lp)
        }
        barBtnRef = WeakReference(btn)
    }

    private fun onSpeedTestClicked(fragment: AbstractPlayerFragment<*>) {
        val act = currentActivity() ?: fragment.activity ?: return
        val links = readAvailableLinks(fragment)
        if (links.isEmpty()) {
            Toast.makeText(act, "Test edilecek alternatif sunucu bulunamadı", Toast.LENGTH_SHORT).show()
            return
        }
        val curName = readCurrentLinkName(fragment)
        SpeedTestDialog.show(act, links, curName, engine) { chosen ->
            switchPlayerToLink(fragment, chosen)
        }
    }

    private fun readAvailableLinks(fragment: AbstractPlayerFragment<*>): List<ExtractorLink> {
        var cur: Class<*>? = fragment.javaClass
        while (cur != null) {
            for (f in cur.declaredFields) {
                val n = f.name.lowercase()
                if (n.contains("currentlinks") || n == "links") {
                    try {
                        f.isAccessible = true
                        val v = f.get(fragment) as? Collection<*> ?: continue
                        val links = v.filterIsInstance<ExtractorLink>()
                        if (links.isNotEmpty()) return links
                    } catch (_: Throwable) {
                    }
                }
            }
            cur = cur.superclass
        }
        return emptyList()
    }

    private fun readCurrentLinkName(fragment: AbstractPlayerFragment<*>): String? {
        return try {
            val p = fragment.player
            val f = p.javaClass.declaredFields.firstOrNull { it.name.lowercase().contains("currentlink") }
            f?.isAccessible = true
            (f?.get(p) as? ExtractorLink)?.name
        } catch (_: Throwable) {
            null
        }
    }

    private fun switchPlayerToLink(fragment: AbstractPlayerFragment<*>, target: ExtractorLink) {
        val act = currentActivity() ?: fragment.activity
        try {
            // Try GeneratorPlayer.loadLink(ExtractorLink) or reloadPlayer with matching link
            var cur: Class<*>? = fragment.javaClass
            while (cur != null) {
                val method = cur.declaredMethods.firstOrNull { m ->
                    (m.name == "loadLink" || m.name == "selectSource" || m.name == "switchSource") &&
                        m.parameterTypes.size == 1 &&
                        ExtractorLink::class.java.isAssignableFrom(m.parameterTypes[0])
                }
                if (method != null) {
                    method.isAccessible = true
                    method.invoke(fragment, target)
                    act?.let { Toast.makeText(it, "⚡ Geçildi: ${target.name}", Toast.LENGTH_SHORT).show() }
                    return
                }
                cur = cur.superclass
            }
            // Fallback: update IPlayer's currentLink/reload if supported
            val p = fragment.player
            val loadMethod = p.javaClass.methods.firstOrNull { m ->
                m.name == "loadPlayer" && m.parameterTypes.isNotEmpty() &&
                    ExtractorLink::class.java.isAssignableFrom(m.parameterTypes[0])
            }
            if (loadMethod != null) {
                val args = Array<Any?>(loadMethod.parameterTypes.size) { idx ->
                    when (idx) {
                        0 -> target
                        else -> null
                    }
                }
                loadMethod.invoke(p, *args)
                act?.let { Toast.makeText(it, "⚡ Geçildi: ${target.name}", Toast.LENGTH_SHORT).show() }
                return
            }
        } catch (_: Throwable) {
        }
        act?.let { Toast.makeText(it, "Kaynak seçildi: ${target.name}", Toast.LENGTH_SHORT).show() }
    }

    private fun detachButton() {
        monitorJob?.cancel()
        monitorJob = null
        val btn = barBtnRef?.get()
        val parent = btn?.parent as? ViewGroup
        if (btn != null && parent != null) {
            try { parent.removeView(btn) } catch (_: Throwable) {}
        }
        barBtnRef = null
        activeFragmentRef = null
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
            if (f is AbstractPlayerFragment<*>) {
                attachToPlayer(f)
            }
        }
        override fun onFragmentPaused(fm: FragmentManager, f: Fragment) {
            if (f is AbstractPlayerFragment<*> && activeFragmentRef?.get() === f) {
                detachButton()
            }
        }
        override fun onFragmentDestroyed(fm: FragmentManager, f: Fragment) {
            if (f is AbstractPlayerFragment<*> && activeFragmentRef?.get() === f) {
                detachButton()
            }
        }
    }

    companion object {
        private const val BTN_TAG = "superen_hiztesti_btn"
    }
}
