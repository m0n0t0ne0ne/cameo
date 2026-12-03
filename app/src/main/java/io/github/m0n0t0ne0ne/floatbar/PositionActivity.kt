package io.github.m0n0t0ne0ne.floatbar

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Place the bar exactly, and lock it there, on the home screen so it's lined up against the wallpaper
 * and icons: arrows right above and below the bar, and a panel along the bottom that lowers like a
 * shade. The bar on screen moves along; leaving without Apply puts it back.
 */
class PositionActivity : UiActivity() {

    private lateinit var live: Prefs
    private var oldLeft = false
    private var oldY = 0f
    private var locked = false
    private var applied = false

    private lateinit var value: TextView
    private lateinit var seek: SeekBar
    private lateinit var edge: Segmented
    /** The side [edge] currently shows. */
    private var shownLeft: Boolean? = null
    private lateinit var panel: LinearLayout
    private lateinit var handle: View
    private lateinit var controls: LinearLayout
    private lateinit var up: View
    private lateinit var down: View

    /** Follows the bar when it's dragged by hand, too. */
    private val moved = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> show() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        live = Prefs(this)
        oldLeft = live.onLeft
        oldY = live.centerYFraction
        locked = live.positionLocked
        setContentView(buildUi())
        show()
        live.listen(moved)
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { close() }
        }
    }

    @Deprecated("Used below Android 13; newer versions use the back callback.")
    override fun onBackPressed() = close()

    override fun onDestroy() {
        live.unlisten(moved)
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        BarController.placing = { placeArrows() }
    }

    /** Left without Apply, by going back, home or to another app. */
    override fun onStop() {
        super.onStop()
        BarController.placing = null
        if (!applied && (live.onLeft != oldLeft || live.centerYFraction != oldY)) {
            live.onLeft = oldLeft
            live.centerYFraction = oldY
            BarController.reposition()
        }
        finish()
    }

    /** Back to the settings, which are still open behind the home screen. */
    private fun close() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    // ------------------------------------------------------------ placing

    private val barHalf by lazy { BarView(this).collapsedH / 2f }

    /** How far up and down the bar's centre can go, as a fraction of the screen's height. */
    private fun range(): ClosedFloatingPointRange<Float> {
        val m = windowManager.currentWindowMetrics
        val insets = m.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val h = m.bounds.height().toFloat()
        return (insets.top + barHalf) / h..(h - insets.bottom - barHalf) / h
    }

    private fun show() {
        val r = range()
        val t = (live.centerYFraction.coerceIn(r) - r.start) / (r.endInclusive - r.start)
        value.text = String.format(java.util.Locale.getDefault(), "%.1f%% down", t * 100)
        seek.progress = (t * STEPS).roundToInt()
        if (shownLeft != live.onLeft) {
            shownLeft = live.onLeft
            edge.render()
        }
        placeArrows()
    }

    /**
     * Puts the arrows right above and below the bar, or the dock when it's open, clear of the panel
     * and the status bar: where one side has no room, both go to the other. An open column is too
     * tall for that, so they stand beside it.
     */
    private fun placeArrows() {
        val root = panel.parent as? View ?: return
        if (root.height == 0) return
        val size = dp(ARROW).toFloat()
        val gap = dp(GAP).toFloat()
        val centre = live.centerYFraction.coerceIn(range()) * windowManager.currentWindowMetrics.bounds.height()
        val bar = BarController.footprint()
        val top = bar?.top ?: (centre - barHalf)
        val bottom = bar?.bottom ?: (centre + barHalf)
        val inwards = (bar?.width ?: 0f) + gap
        val first = root.rootWindowInsets.getInsets(WindowInsets.Type.systemBars()).top.toFloat()
        val last = panel.top + panel.translationY - gap - size
        val pair = size + gap
        when {
            inwards > gap -> {
                up.y = (centre - size - gap / 2).coerceIn(first, maxOf(first, last - pair))
                down.y = up.y + pair
            }
            bottom + gap > last -> {
                down.y = minOf(top - gap - size, last)
                up.y = down.y - pair
            }
            top - gap - size < first -> {
                up.y = bottom + gap
                down.y = up.y + pair
            }
            else -> {
                up.y = top - gap - size
                down.y = bottom + gap
            }
        }
        for (v in listOf(up, down)) v.x = if (live.onLeft) inwards else root.width - inwards - size
    }

    private fun moveTo(y: Float) {
        live.centerYFraction = y.coerceIn(range())
        BarController.reposition()
    }

    // ------------------------------------------------------------ UI

    private fun buildUi(): FrameLayout {
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = GradientDrawable().apply {
                val r = dp(28f).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(surface)
            }
            setOnApplyWindowInsetsListener { v, insets ->
                v.setPadding(dp(20f), 0, dp(20f), insets.getInsets(WindowInsets.Type.systemBars()).bottom + dp(12f))
                insets
            }
        }
        value = text("", 14f, muted, Fonts.sans)
        seek = slider(STEPS, 0, "Height on the screen") { p, fromUser ->
            if (fromUser) range().let { moveTo(it.start + (it.endInclusive - it.start) * p / STEPS) }
        }
        // A tab of the panel's colour, all that's left of the panel once it's lowered.
        val tab = FrameLayout(this).apply {
            background = GradientDrawable().apply { cornerRadius = dp(14f).toFloat(); setColor(surface) }
            addView(View(this@PositionActivity).apply {
                background = GradientDrawable().apply { cornerRadius = dp(2f).toFloat(); setColor(muted) }
            }, FrameLayout.LayoutParams(dp(40f), dp(4f), Gravity.CENTER))
        }
        handle = FrameLayout(this).apply {
            addView(tab, FrameLayout.LayoutParams(dp(88f), dp(28f), Gravity.CENTER))
        }
        panel.addView(handle, lp(height = HANDLE_H))
        controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(controls)
        controls.addView(row().apply {
            addView(text("POSITION", 18f, fg, Fonts.dot).apply { letterSpacing = 0.12f },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(value)
        })
        if (!live.barEnabled || !Bar.canShow(this)) {
            controls.addView(text("Turn on Show bar in Cameo to see it move.", 13f, muted, Fonts.sans), lp(top = 4f))
        }
        edge = Segmented(
            options = { listOf("left" to "Left", "right" to "Right") },
            selected = { if (live.onLeft) "left" else "right" },
            pick = { live.onLeft = it == "left"; BarController.reposition() },
        )
        controls.addView(line("Edge", edge.view), lp(top = 4f))
        controls.addView(line("Height", seek))
        controls.addView(line("Lock", rightAligned(switch { on -> locked = on }.apply { isChecked = locked })))
        controls.addView(primaryButton("APPLY") {
            live.positionLocked = locked
            applied = true
            toast("Applied")
            close()
        }, lp(top = 4f, height = 48f))

        up = nudge("Move up", "▲", -1)
        down = nudge("Move down", "▼", 1)
        panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> panel.post { placeArrows() } }
        setupShade()

        return FrameLayout(this).apply {
            addView(up, FrameLayout.LayoutParams(dp(ARROW), dp(ARROW)))
            addView(down, FrameLayout.LayoutParams(dp(ARROW), dp(ARROW)))
            addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        }
    }

    // ------------------------------------------------------------ shade

    /** How far the panel goes down: until only its handle shows. */
    private val shadeTravel get() = (panel.height - handle.height - panel.paddingBottom).coerceAtLeast(1).toFloat()

    private fun lower(by: Float) {
        panel.translationY = by.coerceIn(0f, shadeTravel)
        val down = panel.translationY / shadeTravel
        controls.alpha = 1f - down
        panel.background.alpha = ((1f - down) * 255).roundToInt()
        controls.visibility = if (down == 1f) View.INVISIBLE else View.VISIBLE
        handle.contentDescription = if (down == 1f) "Raise the panel" else "Lower the panel"
        placeArrows()
    }

    /** Drag the handle to lower or raise the panel, or tap it. */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupShade() {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downY = 0f
        var start = 0f
        var dragging = false
        var settle: ValueAnimator? = null
        fun slide(down: Boolean) {
            settle?.cancel()
            settle = ValueAnimator.ofFloat(panel.translationY, if (down) shadeTravel else 0f).apply {
                duration = 200
                interpolator = DecelerateInterpolator()
                addUpdateListener { lower(it.animatedValue as Float) }
                start()
            }
        }
        handle.contentDescription = "Lower the panel"
        handle.setOnClickListener { slide(down = panel.translationY < shadeTravel / 2) }
        handle.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    settle?.cancel()
                    downY = e.rawY; start = panel.translationY; dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.rawY - downY) > slop) dragging = true
                    if (dragging) lower(start + e.rawY - downY)
                }
                // A clear pull either way is enough; it needn't reach halfway.
                MotionEvent.ACTION_UP -> if (dragging) slide(down = e.rawY > downY) else v.performClick()
                MotionEvent.ACTION_CANCEL -> slide(down = panel.translationY > shadeTravel / 2)
            }
            true
        }
    }

    /** Moves the bar by [px] pixels a tap, and on while held. */
    @SuppressLint("ClickableViewAccessibility")
    private fun nudge(label: String, glyph: String, px: Int) = text(glyph, 16f, fg, Fonts.sans).apply {
        gravity = Gravity.CENTER
        contentDescription = label
        background = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#33FFFFFF")),
            GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(surface); setStroke(dp(1f), off) },
            null,
        )
        fun step() = moveTo(live.centerYFraction.coerceIn(range()) + px.toFloat() / windowManager.currentWindowMetrics.bounds.height())
        setOnClickListener { step() }
        // Held by finger, not by place: the arrow moves along with the bar, out from under the finger.
        var held = false
        val keepGoing = object : Runnable {
            override fun run() {
                // Gone to another app with the arrow still held: the bar is back in its old place.
                if (BarController.placing == null) return
                held = true
                step()
                postDelayed(this, 30)
            }
        }
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    held = false
                    v.isPressed = true
                    v.postDelayed(keepGoing, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    v.removeCallbacks(keepGoing)
                    if (!held && e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                }
            }
            true
        }
    }

    companion object {
        private const val STEPS = 1000

        /** The panel's handle, and the arrows: their size, and their distance from the bar and the edge (dp). */
        private const val HANDLE_H = 32f
        private const val ARROW = 48f
        private const val GAP = 12f

        /** Goes to the home screen with the panel over it. */
        fun open(from: Activity) {
            from.startActivities(arrayOf(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                Intent(from, PositionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ))
        }
    }
}
