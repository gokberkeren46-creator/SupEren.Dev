package com.gokberkeren.birlikteizle

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.app.UiModeManager
import android.content.Context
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
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.random.Random

/**
 * Lightweight programmatic overlay attached to the active player screen:
 * - On Tablet / Phone: Keeps the fast top-right `😊` trigger + horizontal picker bar.
 * - On Android TV: Appends a native-feeling `😊 Tepki` button to the VERY END of
 *   CloudStream's `bottom_player_bar` (after Sources / Tracks / Speed) and opens
 *   a D-pad friendly emoji strip directly above it, restoring focus cleanly.
 */
class EmojiOverlay(private val roomManager: RoomManager) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var hostParent: ViewGroup? = null
    private var overlayRoot: FrameLayout? = null
    private var pickerBar: LinearLayout? = null
    private var triggerBtn: TextView? = null
    private var tvBottomBarRef: ViewGroup? = null
    private var tvBarBtn: TextView? = null
    private var isTvDevice: Boolean = false
    private var hidePickerRunnable: Runnable? = null

    private fun checkTvMode(ctx: Context): Boolean {
        val uiMode = ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        return uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    fun attach(container: ViewGroup) {
        if (hostParent === container && overlayRoot != null) {
            ensureTvBottomButton()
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
        }

        QUICK_EMOJIS.forEach { emoji ->
            val btn = TextView(ctx).apply {
                text = emoji
                textSize = if (isTvDevice) 22f else 20f
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                background = focusableCircleBg(ctx, 0x00000000, 0xAA6366F1.toInt())
                val size = if (isTvDevice) dp(44) else dp(38)
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
                setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN &&
                        (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE || keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
                    ) {
                        hidePicker(restoreTvFocus = true)
                        true
                    } else {
                        false
                    }
                }
                setOnClickListener {
                    roomManager.sendReaction(emoji)
                    hidePicker(restoreTvFocus = true)
                }
            }
            bar.addView(btn)
        }

        if (isTvDevice) {
            // TV: place picker bar floating cleanly above the right side of bottom_player_bar
            val pickerLp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                bottomMargin = dp(88)
                marginEnd = dp(28)
            }
            root.addView(bar, pickerLp)
        } else {
            // Tablet / Phone: keep top-right controls row `[ picker bar ] [ 😊 trigger ]`
            val controlsRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                ).apply {
                    topMargin = dp(18)
                    marginEnd = dp(18)
                }
            }
            bar.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }

            val trigger = TextView(ctx).apply {
                text = "😊"
                textSize = 19f
                gravity = Gravity.CENTER
                alpha = 0.72f
                isFocusable = true
                isClickable = true
                background = focusableCircleBg(ctx, 0x99121622.toInt(), 0xCC6366F1.toInt())
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
                setOnFocusChangeListener { _, hasFocus ->
                    alpha = if (hasFocus) 1.0f else 0.72f
                }
                setOnClickListener {
                    if (bar.visibility == View.VISIBLE) {
                        hidePicker(restoreTvFocus = false)
                    } else {
                        showPicker()
                    }
                }
            }

            controlsRow.addView(bar)
            controlsRow.addView(trigger)
            root.addView(controlsRow)
            triggerBtn = trigger
        }

        container.addView(root)
        hostParent = container
        overlayRoot = root
        pickerBar = bar

        if (isTvDevice) {
            ensureTvBottomButton()
        }
        updateVisibility()
    }

    /**
     * Ensures the TV `😊 Tepki` button is attached to `bottom_player_bar` and ALWAYS sits
     * as the very last child at the end of the row.
     */
    fun ensureTvBottomButton() {
        if (!isTvDevice) return
        val container = hostParent ?: return
        val ctx = container.context
        val barId = ctx.resources.getIdentifier("bottom_player_bar", "id", ctx.packageName)
        if (barId == 0) return
        val bottomBar = container.findViewById<ViewGroup>(barId) ?: return
        tvBottomBarRef = bottomBar

        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()

        var btn = tvBarBtn
        if (btn == null) {
            val normalBg = GradientDrawable().apply {
                setColor(0x33FFFFFF)
                cornerRadius = dp(20).toFloat()
            }
            val focusedBg = GradientDrawable().apply {
                setColor(0xFF6366F1.toInt())
                cornerRadius = dp(20).toFloat()
                setStroke(dp(2), Color.WHITE)
            }
            btn = TextView(ctx).apply {
                tag = TV_BAR_BTN_TAG
                id = View.generateViewId()
                text = "😊 Tepki"
                textSize = 13f
                setTextColor(Color.WHITE)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), focusedBg)
                    addState(intArrayOf(android.R.attr.state_pressed), focusedBg)
                    addState(intArrayOf(), normalBg)
                }
                isClickable = true
                isFocusable = true
                isFocusableInTouchMode = false
                setOnClickListener {
                    if (pickerBar?.visibility == View.VISIBLE) {
                        hidePicker(restoreTvFocus = true)
                    } else {
                        showPicker()
                    }
                }
            }
            tvBarBtn = btn
        }

        val currentParent = btn.parent as? ViewGroup
        if (currentParent !== bottomBar) {
            currentParent?.let { try { it.removeView(btn) } catch (_: Throwable) {} }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(8)
                gravity = Gravity.CENTER_VERTICAL
            }
            bottomBar.addView(btn, lp)
        } else if (bottomBar.indexOfChild(btn) != bottomBar.childCount - 1) {
            // Always keep it at the very end of bottom_player_bar!
            try {
                bottomBar.removeView(btn)
                bottomBar.addView(btn)
            } catch (_: Throwable) {}
        }

        btn.visibility = if (roomManager.isInRoom()) View.VISIBLE else View.GONE
    }

    fun updateVisibility() {
        val inRoom = roomManager.isInRoom()
        val visible = if (inRoom) View.VISIBLE else View.GONE
        overlayRoot?.visibility = visible
        if (isTvDevice) {
            ensureTvBottomButton()
            tvBarBtn?.visibility = visible
        }
        if (!inRoom) {
            hidePicker(restoreTvFocus = false)
        }
    }

    fun detach() {
        hidePickerRunnable?.let { mainHandler.removeCallbacks(it) }
        hidePickerRunnable = null
        val tvBtn = tvBarBtn
        val tvBar = tvBottomBarRef ?: (tvBtn?.parent as? ViewGroup)
        if (tvBtn != null && tvBar != null) {
            try { tvBar.removeView(tvBtn) } catch (_: Throwable) {}
        }
        tvBarBtn = null
        tvBottomBarRef = null

        val root = overlayRoot
        val parent = hostParent
        if (root != null && parent != null) {
            try {
                parent.removeView(root)
            } catch (_: Throwable) {
            }
        }
        overlayRoot = null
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
            bottomMargin = dp(64)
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

    private fun showPicker() {
        val bar = pickerBar ?: return
        overlayRoot?.bringToFront()
        bar.visibility = View.VISIBLE
        bar.getChildAt(0)?.requestFocus()
        hidePickerRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { hidePicker(restoreTvFocus = isTvDevice) }
        hidePickerRunnable = r
        mainHandler.postDelayed(r, 7_000L)
    }

    private fun hidePicker(restoreTvFocus: Boolean = false) {
        hidePickerRunnable?.let { mainHandler.removeCallbacks(it) }
        hidePickerRunnable = null
        val wasVisible = pickerBar?.visibility == View.VISIBLE
        pickerBar?.visibility = View.GONE
        if (wasVisible && restoreTvFocus && isTvDevice) {
            tvBarBtn?.requestFocus()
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
        private const val TV_BAR_BTN_TAG = "birlikte_tv_emoji_btn"
        private val QUICK_EMOJIS = listOf("😂", "❤️", "🔥", "💀", "😱", "😭", "🤬", "🤯")
    }
}
