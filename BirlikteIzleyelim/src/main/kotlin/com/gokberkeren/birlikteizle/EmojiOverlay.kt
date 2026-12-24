package com.gokberkeren.birlikteizle

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.utils.DataStore
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import kotlin.random.Random

/**
 * Lightweight programmatic overlay attached to the active player screen:
 * - Bottom-right 😊 trigger + horizontal emoji picker bar above seekbar on both TV & Tablet/Phone.
 * - On Android TV:
 *   1) Long-pressing DPAD_UP (>= 380ms) opens the emoji strip immediately
 *      even while CloudStream's player control bar is hidden (zero auto-hide race!).
 *   2) When CloudStream's bottom control bar IS open, dynamically bridges `nextFocusRightId`
 *      from the rightmost visible control button (and `player_ffwd`) to 😊, and Left back.
 * - Picker auto-hide timer is 12 seconds and resets on every D-pad move / focus change.
 */
class EmojiOverlay(private val roomManager: RoomManager) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var hostParent: ViewGroup? = null
    private var overlayRoot: FrameLayout? = null
    private var controlsRowRef: LinearLayout? = null
    private var pickerBar: LinearLayout? = null
    private var triggerBtn: TextView? = null
    private var isTvDevice: Boolean = false
    private var hidePickerRunnable: Runnable? = null
    private var globalLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var lastSyncedTriggerVisible: Boolean? = null

    // TV Window.Callback long-press DPAD_UP hook state
    private var hookedWindowRef: WeakReference<Window>? = null
    private var originalWindowCallback: Window.Callback? = null
    private var proxyWindowCallback: Window.Callback? = null
    private var upHoldRunnable: Runnable? = null
    private var upLongPressConsumed: Boolean = false

    // Saved original nextFocusRightId values so we restore cleanly when leaving room / detaching
    private val savedNextFocusRight = HashMap<Int, Int>()

    private fun checkTvMode(ctx: Context): Boolean {
        val uiMode = ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        if (uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) return true
        val layoutPref = try {
            with(DataStore) { ctx.getDefaultSharedPrefs() }.getInt("app_layout_key", -1)
        } catch (_: Throwable) {
            -1
        }
        if (layoutPref == 1 || layoutPref == 2) return true
        val pm = ctx.packageManager
        return pm.hasSystemFeature("android.software.leanback") ||
            !pm.hasSystemFeature("android.hardware.touchscreen")
    }

    private fun findActivity(ctx: Context?): Activity? {
        var cur = ctx
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }

    fun attach(container: ViewGroup) {
        if (hostParent === container && overlayRoot != null) {
            updateVisibility()
            return
        }
        detach()
        val ctx = container.context
        isTvDevice = checkTvMode(ctx)
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()

        val root = FrameLayout(ctx).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            clipChildren = false
            clipToPadding = false
            isClickable = false
            isFocusable = false
        }

        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(0xE6121622.toInt())
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0x996366F1.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
        }

        QUICK_EMOJIS.forEach { emoji ->
            val btn = TextView(ctx).apply {
                text = emoji
                textSize = if (isTvDevice) 22f else 20f
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                background = focusableCircleBg(ctx, 0x00000000, 0xCC6366F1.toInt())
                val size = if (isTvDevice) dp(44) else dp(38)
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
                setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus && bar.visibility == View.VISIBLE) {
                        resetHideTimer()
                    }
                }
                setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (keyCode == KeyEvent.KEYCODE_BACK ||
                            keyCode == KeyEvent.KEYCODE_ESCAPE ||
                            keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                        ) {
                            hidePicker(restoreFocus = isTvDevice)
                            return@setOnKeyListener true
                        }
                        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                            keyCode == KeyEvent.KEYCODE_DPAD_UP
                        ) {
                            resetHideTimer()
                        }
                    }
                    false
                }
                setOnClickListener {
                    roomManager.sendReaction(emoji)
                    hidePicker(restoreFocus = false)
                }
            }
            bar.addView(btn)
        }

        // Bottom-right controls row `[ picker bar ] [ 😊 trigger ]` above seekbar on BOTH TV and Tablet/Phone
        val controlsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                bottomMargin = dp(if (isTvDevice) 78 else 72)
                marginEnd = dp(if (isTvDevice) 24 else 18)
            }
        }

        val triggerSize = if (isTvDevice) dp(48) else dp(42)
        val trigger = TextView(ctx).apply {
            id = View.generateViewId()
            text = TRIGGER_EMOJI
            textSize = if (isTvDevice) 21f else 19f
            gravity = Gravity.CENTER
            alpha = 0.78f
            isFocusable = true
            isClickable = true
            background = focusableCircleBg(ctx, 0x99121622.toInt(), 0xCC6366F1.toInt())
            layoutParams = LinearLayout.LayoutParams(triggerSize, triggerSize)
            setOnFocusChangeListener { _, hasFocus ->
                alpha = if (hasFocus) 1.0f else 0.78f
            }
            setOnClickListener {
                if (bar.visibility == View.VISIBLE) {
                    hidePicker(restoreFocus = false)
                } else {
                    showPicker()
                }
            }
        }

        controlsRow.addView(bar)
        controlsRow.addView(trigger)
        root.addView(controlsRow)

        container.addView(root)
        hostParent = container
        overlayRoot = root
        controlsRowRef = controlsRow
        pickerBar = bar
        triggerBtn = trigger
        lastSyncedTriggerVisible = null

        val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
            syncTriggerWithPlayerControls()
        }
        globalLayoutListener = layoutListener
        try {
            container.viewTreeObserver?.addOnGlobalLayoutListener(layoutListener)
        } catch (_: Throwable) {
        }

        if (isTvDevice) {
            findActivity(ctx)?.window?.let { installWindowKeyHook(it) }
        }

        updateVisibility()
    }

    private fun installWindowKeyHook(window: Window) {
        val currentCb = window.callback ?: return
        if (currentCb === proxyWindowCallback) return
        uninstallWindowKeyHook()

        val proxy = Proxy.newProxyInstance(
            Window.Callback::class.java.classLoader,
            arrayOf(Window.Callback::class.java)
        ) { proxyInstance, method, args ->
            if (method.declaringClass.name == "java.lang.Object") {
                return@newProxyInstance when (method.name) {
                    "equals" -> args?.getOrNull(0) === proxyInstance
                    "hashCode" -> System.identityHashCode(currentCb)
                    "toString" -> "EmojiOverlayWindowCallback($currentCb)"
                    else -> null
                }
            }
            if (method.name == "dispatchKeyEvent" && args != null && args.isNotEmpty()) {
                val event = args[0] as? KeyEvent
                if (event != null && handleInterceptedKeyEvent(event)) {
                    return@newProxyInstance true
                }
            }
            try {
                val invokeArgs: Array<Any?> = if (args == null) emptyArray() else Array(args.size) { args[it] }
                method.invoke(currentCb, *invokeArgs)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as Window.Callback

        hookedWindowRef = WeakReference(window)
        originalWindowCallback = currentCb
        proxyWindowCallback = proxy
        window.callback = proxy
    }

    private fun uninstallWindowKeyHook() {
        upHoldRunnable?.let { mainHandler.removeCallbacks(it) }
        upHoldRunnable = null
        upLongPressConsumed = false

        val win = hookedWindowRef?.get()
        val orig = originalWindowCallback
        val proxy = proxyWindowCallback
        if (win != null && orig != null && win.callback === proxy) {
            try {
                win.callback = orig
            } catch (_: Throwable) {
            }
        }
        hookedWindowRef = null
        originalWindowCallback = null
        proxyWindowCallback = null
    }

    private fun focusedEmojiIndex(bar: LinearLayout): Int {
        for (i in 0 until bar.childCount) {
            if (bar.getChildAt(i)?.hasFocus() == true) return i
        }
        return -1
    }

    private fun handleInterceptedKeyEvent(event: KeyEvent): Boolean {
        if (!isTvDevice || !roomManager.isInRoom()) return false

        // When emoji picker is open, intercept navigation/confirm/back BEFORE CommonActivity/FullScreenPlayer
        // so OK never toggles Play/Pause, Left/Right never seeks video, and Back never exits the player!
        val bar = pickerBar
        if (bar != null && bar.visibility == View.VISIBLE) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (event.action == KeyEvent.ACTION_UP) {
                        upLongPressConsumed = false
                    } else if (event.action == KeyEvent.ACTION_DOWN) {
                        resetHideTimer()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (event.action == KeyEvent.ACTION_DOWN && bar.childCount > 0) {
                        val cur = focusedEmojiIndex(bar).let { if (it < 0) 0 else it }
                        val next = if (cur > 0) cur - 1 else bar.childCount - 1
                        bar.getChildAt(next)?.requestFocus()
                        resetHideTimer()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.action == KeyEvent.ACTION_DOWN && bar.childCount > 0) {
                        val cur = focusedEmojiIndex(bar).let { if (it < 0) 0 else it }
                        val next = if (cur < bar.childCount - 1) cur + 1 else 0
                        bar.getChildAt(next)?.requestFocus()
                        resetHideTimer()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.action == KeyEvent.ACTION_UP && bar.childCount > 0) {
                        val idx = focusedEmojiIndex(bar).let { if (it < 0) 0 else it }
                        bar.getChildAt(idx)?.performClick()
                    }
                    return true
                }
                KeyEvent.KEYCODE_BACK,
                KeyEvent.KEYCODE_ESCAPE,
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action == KeyEvent.ACTION_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                        hidePicker(restoreFocus = false)
                    }
                    return true
                }
            }
            return false
        }

        if (event.keyCode != KeyEvent.KEYCODE_DPAD_UP) {
            if (upHoldRunnable != null) {
                upHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                upHoldRunnable = null
                upLongPressConsumed = false
            }
            return false
        }

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    upLongPressConsumed = false
                    upHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                    val r = Runnable {
                        if (roomManager.isInRoom() && pickerBar?.visibility != View.VISIBLE) {
                            upLongPressConsumed = true
                            showPicker()
                        }
                    }
                    upHoldRunnable = r
                    mainHandler.postDelayed(r, LONG_PRESS_UP_MS)
                    return false
                } else {
                    val heldMs = event.eventTime - event.downTime
                    if (upLongPressConsumed || heldMs >= LONG_PRESS_UP_MS || event.repeatCount >= 1) {
                        upHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                        upHoldRunnable = null
                        if (!upLongPressConsumed) {
                            upLongPressConsumed = true
                            showPicker()
                        }
                        return true
                    }
                }
            }
            KeyEvent.ACTION_UP -> {
                upHoldRunnable?.let { mainHandler.removeCallbacks(it) }
                upHoldRunnable = null
                if (upLongPressConsumed) {
                    upLongPressConsumed = false
                    return true
                }
            }
        }
        return false
    }

    private fun refreshTvFocusBridge(inRoom: Boolean) {
        if (!isTvDevice) return
        val parent = hostParent ?: return
        val trigger = triggerBtn ?: return
        val ctx = parent.context
        val pkg = ctx.packageName

        if (!inRoom) {
            restoreSavedFocusBridge(parent)
            return
        }

        // Reset previous dynamic right-focus bindings first so newly revealed buttons (e.g. tracks/skip) are never skipped
        restoreSavedFocusBridge(parent)

        // Ensure window hook stays active if CloudStream replaced anything
        findActivity(ctx)?.window?.let { win ->
            if (win.callback !== proxyWindowCallback) {
                installWindowKeyHook(win)
            }
        }

        if (controlsRowRef?.visibility != View.VISIBLE) return

        // Find rightmost currently-visible button in CloudStream's bottom player bar
        var rightmostBottomBtn: View? = null
        for (idName in BOTTOM_BAR_RIGHT_CANDIDATES) {
            val id = ctx.resources.getIdentifier(idName, "id", pkg)
            if (id == 0) continue
            val v = parent.findViewById<View>(id) ?: continue
            if (v.visibility == View.VISIBLE && v.isShown && v.isFocusable) {
                rightmostBottomBtn = v
                break
            }
        }

        if (rightmostBottomBtn != null) {
            if (!savedNextFocusRight.containsKey(rightmostBottomBtn.id)) {
                savedNextFocusRight[rightmostBottomBtn.id] = rightmostBottomBtn.nextFocusRightId
            }
            rightmostBottomBtn.nextFocusRightId = trigger.id
            trigger.nextFocusLeftId = rightmostBottomBtn.id
            trigger.nextFocusDownId = rightmostBottomBtn.id
        }

        // Also bridge center Fast-Forward button (`player_ffwd`) -> Right jumps to 😊 instead of wrapping to Rewind
        val ffwdId = ctx.resources.getIdentifier("player_ffwd", "id", pkg)
        if (ffwdId != 0) {
            val ffwd = parent.findViewById<View>(ffwdId)
            if (ffwd != null && ffwd.isFocusable) {
                if (!savedNextFocusRight.containsKey(ffwd.id)) {
                    savedNextFocusRight[ffwd.id] = ffwd.nextFocusRightId
                }
                ffwd.nextFocusRightId = trigger.id
                if (rightmostBottomBtn == null) {
                    trigger.nextFocusLeftId = ffwd.id
                }
            }
        }
    }

    private fun restoreSavedFocusBridge(parent: ViewGroup) {
        for ((viewId, origRightId) in savedNextFocusRight) {
            try {
                parent.findViewById<View>(viewId)?.let { it.nextFocusRightId = origRightId }
            } catch (_: Throwable) {
            }
        }
        savedNextFocusRight.clear()
    }

    private fun isCloudStreamControlsVisible(parent: ViewGroup): Boolean {
        val ctx = parent.context
        val pkg = ctx.packageName
        for (idName in PLAYER_CONTROLS_INDICATOR_IDS) {
            val id = ctx.resources.getIdentifier(idName, "id", pkg)
            if (id == 0) continue
            val v = parent.findViewById<View>(id) ?: continue
            return v.visibility == View.VISIBLE && v.alpha > 0.05f
        }
        return true
    }

    private fun syncTriggerWithPlayerControls() {
        val parent = hostParent ?: return
        val row = controlsRowRef ?: return
        val inRoom = roomManager.isInRoom()
        if (!inRoom) {
            if (row.visibility != View.GONE) row.visibility = View.GONE
            lastSyncedTriggerVisible = false
            return
        }
        val pickerOpen = pickerBar?.visibility == View.VISIBLE
        val shouldShow = pickerOpen || isCloudStreamControlsVisible(parent)
        if (lastSyncedTriggerVisible == shouldShow) return
        lastSyncedTriggerVisible = shouldShow
        row.visibility = if (shouldShow) View.VISIBLE else View.GONE
        if (shouldShow && isTvDevice) {
            refreshTvFocusBridge(true)
        }
    }

    fun updateVisibility() {
        val inRoom = roomManager.isInRoom()
        // Keep root visible while in room so incoming floating reaction bubbles always render even when controls hide!
        overlayRoot?.visibility = if (inRoom) View.VISIBLE else View.GONE
        if (!inRoom) {
            hidePicker(restoreFocus = false)
        }
        syncTriggerWithPlayerControls()
        refreshTvFocusBridge(inRoom)
    }

    fun detach() {
        hidePickerRunnable?.let { mainHandler.removeCallbacks(it) }
        hidePickerRunnable = null
        uninstallWindowKeyHook()

        val parent = hostParent
        val listener = globalLayoutListener
        if (parent != null && listener != null) {
            try {
                parent.viewTreeObserver?.removeOnGlobalLayoutListener(listener)
            } catch (_: Throwable) {
            }
        }
        globalLayoutListener = null
        lastSyncedTriggerVisible = null

        if (parent != null) {
            restoreSavedFocusBridge(parent)
        }

        val root = overlayRoot
        if (root != null && parent != null) {
            try {
                parent.removeView(root)
            } catch (_: Throwable) {
            }
        }
        overlayRoot = null
        controlsRowRef = null
        hostParent = null
        pickerBar = null
        triggerBtn = null
    }

    fun showFloatingReaction(reaction: EmojiReaction) {
        val root = overlayRoot ?: return
        if (!roomManager.isInRoom()) return
        root.bringToFront()
        val ctx = root.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()

        val bubble = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = false
            isFocusable = false
        }

        val emojiView = TextView(ctx).apply {
            text = reaction.emoji
            textSize = 36f
            gravity = Gravity.CENTER
            setShadowLayer(6f, 0f, 2f, 0xAA000000.toInt())
        }
        val nameView = TextView(ctx).apply {
            text = reaction.senderName.take(14)
            textSize = 11f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply {
                setColor(0x99121622.toInt())
                cornerRadius = dp(10).toFloat()
            }
        }
        bubble.addView(emojiView)
        bubble.addView(nameView)

        val jitterEnd = dp(24 + Random.nextInt(0, 96))
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END
        ).apply {
            bottomMargin = dp(126)
            marginEnd = jitterEnd
        }
        root.addView(bubble, lp)

        val risePx = -dp(240 + Random.nextInt(0, 70)).toFloat()
        val driftX = dp(Random.nextInt(-28, 28)).toFloat()

        val moveY = ObjectAnimator.ofFloat(bubble, View.TRANSLATION_Y, 0f, risePx).apply {
            duration = 2400L
            interpolator = DecelerateInterpolator()
        }
        val moveX = ObjectAnimator.ofFloat(bubble, View.TRANSLATION_X, 0f, driftX).apply {
            duration = 2400L
        }
        val scaleX = ObjectAnimator.ofFloat(bubble, View.SCALE_X, 0.6f, 1.15f, 1.0f).apply {
            duration = 450L
        }
        val scaleY = ObjectAnimator.ofFloat(bubble, View.SCALE_Y, 0.6f, 1.15f, 1.0f).apply {
            duration = 450L
        }
        val fadeOut = ObjectAnimator.ofFloat(bubble, View.ALPHA, 1f, 1f, 0f).apply {
            duration = 2400L
        }

        AnimatorSet().apply {
            playTogether(moveY, moveX, scaleX, scaleY, fadeOut)
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    try {
                        root.removeView(bubble)
                    } catch (_: Throwable) {
                    }
                }
            })
            start()
        }
    }

    private fun resetHideTimer() {
        hidePickerRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { hidePicker(restoreFocus = false) }
        hidePickerRunnable = r
        mainHandler.postDelayed(r, PICKER_TIMEOUT_MS)
    }

    fun showPicker() {
        val bar = pickerBar ?: return
        overlayRoot?.bringToFront()
        controlsRowRef?.visibility = View.VISIBLE
        lastSyncedTriggerVisible = true
        bar.visibility = View.VISIBLE
        bar.post { bar.getChildAt(0)?.requestFocus() }
        resetHideTimer()
    }

    private fun hidePicker(restoreFocus: Boolean = false) {
        hidePickerRunnable?.let { mainHandler.removeCallbacks(it) }
        hidePickerRunnable = null
        val wasVisible = pickerBar?.visibility == View.VISIBLE
        pickerBar?.visibility = View.GONE
        lastSyncedTriggerVisible = null
        syncTriggerWithPlayerControls()
        if (wasVisible && restoreFocus && controlsRowRef?.visibility == View.VISIBLE) {
            triggerBtn?.requestFocus()
        }
    }

    private fun focusableCircleBg(ctx: Context, normalColor: Int, focusedColor: Int): StateListDrawable {
        val d = ctx.resources.displayMetrics.density
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(normalColor)
            setStroke((1 * d).toInt(), 0x55FFFFFF)
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(focusedColor)
            setStroke((2 * d).toInt(), Color.WHITE)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }

    companion object {
        private const val PICKER_TIMEOUT_MS = 12_000L
        private const val LONG_PRESS_UP_MS = 380L
        // Explicit UTF-16 surrogate escapes so NO editor/shell encoding can EVER corrupt emojis again!
        private const val TRIGGER_EMOJI = "\uD83D\uDE0A" // 😊
        private val QUICK_EMOJIS = listOf(
            "\uD83D\uDE02", // 😂
            "\u2764\uFE0F", // ❤️
            "\uD83D\uDD25", // 🔥
            "\uD83D\uDC80", // 💀
            "\uD83D\uDE31", // 😱
            "\uD83D\uDE2D", // 😭
            "\uD83E\uDD2C", // 🤬
            "\uD83E\uDD2F"  // 🤯
        )
        private val PLAYER_CONTROLS_INDICATOR_IDS = listOf(
            "player_video_bar",
            "shadow_overlay",
            "player_top_holder"
        )
        private val BOTTOM_BAR_RIGHT_CANDIDATES = listOf(
            "player_skip_episode",
            "player_skip_op",
            "player_compressor_btt",
            "player_tracks_btt",
            "player_sources_btt",
            "player_subtitle_offset_btt",
            "player_speed_btt",
            "player_resize_btt",
            "player_lock"
        )
    }
}
