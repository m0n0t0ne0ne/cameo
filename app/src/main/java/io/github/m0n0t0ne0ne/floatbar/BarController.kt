package io.github.m0n0t0ne0ne.floatbar

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The edge bar itself: its window, layout, touch handling and launch animation. Hosted either by
 * [BarAccessibilityService] (accessibility overlay, no notifications) or by [BarService]
 * (app overlay + foreground service, the fallback).
 */
class BarController(private val ctx: Context, private val windowType: Int) {

    private val wm: WindowManager = ctx.getSystemService(WindowManager::class.java)
    private val prefs = Prefs(ctx)
    private lateinit var bar: BarView
    private lateinit var params: WindowManager.LayoutParams
    var attached = false
        private set

    private var expanded = false
    private var animator: ValueAnimator? = null
    private var apps = emptyList<android.content.ComponentName>()

    // Drag state
    private var downRawX = 0f
    private var downRawY = 0f
    private var downWinX = 0
    private var downWinY = 0
    private var moved = false

    /** Re-read the chosen apps and style; optionally open the dock. */
    fun refresh(expandAfter: Boolean) {
        if (!attached) return
        loadApps()
        if (expandAfter) expand() else relayout()
    }

    /** Hide the bar (e.g. on the lock screen) without tearing the window down. */
    fun setHidden(hidden: Boolean) {
        if (!attached) return
        val v = if (hidden) android.view.View.GONE else android.view.View.VISIBLE
        if (bar.visibility == v) return
        if (hidden) collapseInstantly()
        bar.visibility = v
    }

    fun onConfigurationChanged() {
        if (!attached) return
        // Graphite and the wallpaper colours come from the system theme, which may have changed.
        bar.style = BarStyle.from(ctx, prefs)
        bar.apps = icons()
        relayout()
    }

    /** Move to the place in [prefs], which the settings screen's position tool changes. */
    private fun reposition() {
        if (!attached || bar.dragging) return
        // Finish any opening or closing at once, rather than stopping it halfway.
        animator?.cancel()
        bar.progress = if (expanded) 1f else 0f
        relayout()
    }

    /**
     * The part of the screen the position tool's arrows keep clear of: the closed bar, or the open
     * dock. A row dock counts as open either way, as it opens around the bar.
     */
    private fun footprint(): Footprint {
        val s = screen()
        val cTop = collapsedTop(s)
        val cBottom = cTop + bar.collapsedH
        if (!bar.horizontal && !expanded) return Footprint(cTop, cBottom, 0f)
        val eTop = expandedTop(s)
        val width = if (bar.horizontal) 0f else bar.openW(apps.size)
        return Footprint(minOf(cTop, eTop), maxOf(cBottom, eTop + bar.openH(apps.size)), width)
    }

    /** A new wallpaper brings new colours: recolour the bar when it uses them. */
    private val wallpaperListener = android.app.WallpaperManager.OnColorsChangedListener { _, which ->
        if (attached && which and android.app.WallpaperManager.FLAG_SYSTEM != 0) {
            bar.style = BarStyle.from(ctx, prefs)
            bar.apps = icons()
        }
    }

    fun destroy() {
        if (current === this) current = null
        animator?.cancel()
        snapWorker.shutdown()
        try {
            android.app.WallpaperManager.getInstance(ctx).removeOnColorsChangedListener(wallpaperListener)
        } catch (_: Exception) {}
        if (attached) {
            try { wm.removeView(bar) } catch (_: Exception) {}
            attached = false
        }
    }

    // ------------------------------------------------------------------ apps

    private fun loadApps() {
        val (first, second) = prefs.rows().let { (a, b) ->
            a.filter { Apps.exists(ctx, it) } to b.filter { Apps.exists(ctx, it) }
        }
        apps = first + second
        bar.shape = prefs.barShape
        bar.horizontal = prefs.openHorizontal
        bar.firstLine = first.size
        bar.style = BarStyle.from(ctx, prefs)
        bar.apps = icons()
        Shiz.setManagedPackages(apps.map { it.packageName })
        refreshRunning()
    }

    private fun icons() = bar.dp(BarView.ICON).roundToInt().let { size ->
        apps.map { Apps.roundIcon(ctx, it, size, prefs.iconStyle) }
    }

    private fun refreshRunning() {
        // No running indicators: an app is either open as a pop-up or closed.
        bar.running = emptyList()
    }

    // ------------------------------------------------------------- geometry

    private data class Screen(val w: Int, val h: Int, val top: Int, val bottom: Int)

    private fun screen(): Screen {
        val m = wm.currentWindowMetrics
        val insets = m.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        return Screen(m.bounds.width(), m.bounds.height(), insets.top, insets.bottom)
    }

    private fun collapsedTop(s: Screen): Float {
        val cy = prefs.centerYFraction * s.h
        return (cy - bar.collapsedH / 2f).coerceIn(s.top.toFloat(), s.h - s.bottom - bar.collapsedH)
    }

    /**
     * The column opens from the sliver's top edge and grows downward, so nothing appears to jump;
     * the row opens centred on the sliver. Either only moves when there isn't room on screen.
     */
    private fun expandedTop(s: Screen): Float {
        // The row may run all the way across, stopping as far short of the far edge as the
        // Capsule floats off its own (which also leaves the shadow room).
        bar.maxLength = if (bar.horizontal) s.w - bar.dp(BarView.CAPSULE_GAP) else (s.h - s.bottom - s.top).toFloat()
        val eh = bar.openH(apps.size)
        val max = (s.h - s.bottom - eh).coerceAtLeast(s.top.toFloat())
        val cTop = collapsedTop(s)
        val want = if (bar.horizontal) cTop + (bar.collapsedH - eh) / 2f else cTop
        return want.coerceIn(s.top.toFloat(), max)
    }

    /** Small window that only covers the sliver (plus shadow room). */
    private fun layoutCollapsed() {
        val s = screen()
        val w = (bar.collapsedW + bar.pad).roundToInt()
        val h = (bar.collapsedH + 2 * bar.pad).roundToInt()
        val top = collapsedTop(s)
        params.width = w
        params.height = h
        params.x = if (prefs.onLeft) 0 else s.w - w
        params.y = (top - bar.pad).roundToInt()
        bar.onLeft = prefs.onLeft
        bar.collapsedTop = bar.pad
        bar.expandedTop = bar.pad
        update()
    }

    /** Window big enough for both the sliver and the open dock, so the animation can run inside it. */
    private fun layoutOpen() {
        val s = screen()
        val cTop = collapsedTop(s)
        val eTop = expandedTop(s)
        val winTop = minOf(cTop, eTop) - bar.pad
        val winBottom = maxOf(cTop + bar.collapsedH, eTop + bar.openH(apps.size)) + bar.pad
        val w = (maxOf(bar.collapsedW, bar.openW(apps.size)) + bar.pad).roundToInt()
        params.width = w
        params.height = (winBottom - winTop).roundToInt()
        params.x = if (prefs.onLeft) 0 else s.w - w
        params.y = winTop.roundToInt()
        bar.onLeft = prefs.onLeft
        bar.collapsedTop = cTop - winTop
        bar.expandedTop = eTop - winTop
        update()
    }

    /**
     * The system animates an overlay window sliding to its new position whenever its position
     * changes, which made the bar drift up and back. Turn that off.
     */
    private fun disableMoveAnimation(lp: WindowManager.LayoutParams) {
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            lp.setCanPlayMoveAnimation(false)
            return
        }
        try {
            val f = WindowManager.LayoutParams::class.java.getField("privateFlags")
            f.setInt(lp, f.getInt(lp) or 0x00000040) // PRIVATE_FLAG_NO_MOVE_ANIMATION
        } catch (_: Throwable) {
        }
    }

    private fun relayout() {
        if (expanded) layoutOpen() else layoutCollapsed()
        bar.invalidate()
    }

    private fun update() {
        if (attached) wm.updateViewLayout(bar, params)
    }

    // ----------------------------------------------------------- open/close

    private fun expand() {
        if (expanded) return
        expanded = true
        expandedAt = SystemClock.uptimeMillis()
        refreshRunning()
        layoutOpen()
        bar.scroll = 0f
        animate(1f)
        placing?.invoke()
    }

    private fun collapseInstantly() {
        animator?.cancel()
        expanded = false
        bar.progress = 0f
        layoutCollapsed()
    }

    private fun collapse() {
        if (!expanded) return
        expanded = false
        animate(0f) { layoutCollapsed() }
        placing?.invoke()
    }

    private fun animate(target: Float, end: (() -> Unit)? = null) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(bar.progress, target).apply {
            duration = 320
            interpolator = DecelerateInterpolator(2f)
            addUpdateListener { bar.progress = it.animatedValue as Float }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!cancelled) end?.invoke()
                }
            })
            start()
        }
    }

    // --------------------------------------------------------------- touch

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouch() {
        val slop = bar.dp(4f)
        bar.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                // The position tool's arrows move the open dock too.
                if (placing != null) return@setOnTouchListener true
                // Ignore stray outside events that arrive while the dock is still opening.
                if (SystemClock.uptimeMillis() - expandedAt > 400) collapse()
                return@setOnTouchListener true
            }
            if (expanded) {
                // While it's being placed, a tap on the dock only closes it.
                if (placing == null) handleDockTouch(e)
                else if (e.actionMasked == MotionEvent.ACTION_DOWN) collapse()
                return@setOnTouchListener true
            }
            // The rest of a press on the open dock, which closed under the finger (a long press that
            // opened a pop-up). Taken for a drag, it moved the bar.
            if (!pressedClosed && e.actionMasked != MotionEvent.ACTION_DOWN) return@setOnTouchListener true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    animator?.cancel()
                    downRawX = e.rawX; downRawY = e.rawY
                    downWinX = params.x; downWinY = params.y
                    moved = false
                    pressedClosed = true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    if (prefs.positionLocked && !bar.dragging) {
                        // Locked in place: a press that slides well off the bar is no longer a tap.
                        if (abs(dx) > 6 * slop || abs(dy) > 6 * slop) pressedClosed = false
                        return@setOnTouchListener true
                    }
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) {
                        moved = true
                        startDrag()
                    }
                    if (moved) {
                        params.x = (dragStartX + dx).roundToInt()
                        params.y = (downWinY + dy).roundToInt()
                        update()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    // Only a press that began on the closed bar opens it: the tail of the tap that
                    // just launched an app (the dock closes under the finger) must not reopen the
                    // dock over the app.
                    val opens = pressedClosed && SystemClock.uptimeMillis() - lastLaunchAt > 700
                    pressedClosed = false
                    if (moved) endDrag() else if (opens) expand()
                }
                MotionEvent.ACTION_CANCEL -> { pressedClosed = false; if (moved) endDrag() }
            }
            true
        }
    }

    // ---- Dock taps and long-presses ----
    private var expandedAt = 0L
    private var lastLaunchAt = 0L
    /** A press started on the closed bar and hasn't ended yet. */
    private var pressedClosed = false
    private var pressHit: BarView.Hit? = null
    private var longPressed = false
    private val longPress = Runnable {
        val hit = pressHit as? BarView.Hit.App ?: return@Runnable
        longPressed = true
        if (prefs.longPressOpensOtherWay) {
            bar.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            launchApp(hit.index, !prefs.openAsPopUp)
        } else {
            closeApp(hit.index)
        }
    }

    // Scrolling the icons (only when the dock is longer than the screen).
    private var dockDownAlong = 0f
    private var dockScrollStart = 0f
    private var dockScrolling = false

    /** Touch position along the dock: down the column, or away from the edge along the row. */
    private fun along(e: MotionEvent) = when {
        !bar.horizontal -> e.y
        prefs.onLeft -> e.x
        else -> -e.x
    }

    private fun handleDockTouch(e: MotionEvent) {
        if (bar.maxScroll > 0f) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dockDownAlong = along(e); dockScrollStart = bar.scroll; dockScrolling = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val delta = along(e) - dockDownAlong
                    if (!dockScrolling && abs(delta) > ViewConfiguration.get(ctx).scaledTouchSlop) {
                        dockScrolling = true
                        bar.removeCallbacks(longPress)
                        pressHit = null
                    }
                    if (dockScrolling) {
                        bar.scroll = dockScrollStart - delta
                        return
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dockScrolling) {
                    dockScrolling = false
                    pressHit = null
                    return
                }
            }
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                longPressed = false
                // Accept presses once the dock is mostly open; hit-test against its final layout.
                pressHit = if (bar.progress >= 0.6f) bar.hitTest(e.x, e.y) else null
                if (pressHit is BarView.Hit.App) {
                    bar.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (pressHit != null && bar.hitTest(e.x, e.y) != pressHit) {
                    bar.removeCallbacks(longPress)
                    pressHit = null
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                bar.removeCallbacks(longPress)
                pressHit = null
            }
            MotionEvent.ACTION_UP -> {
                bar.removeCallbacks(longPress)
                val hit = pressHit
                pressHit = null
                if (longPressed || hit == null) return
                when (hit) {
                    BarView.Hit.Outside -> collapse()
                    BarView.Hit.Empty -> Unit
                    BarView.Hit.Settings -> {
                        collapse()
                        ctx.startActivity(
                            Intent(ctx, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        )
                    }
                    is BarView.Hit.App -> launchApp(hit.index, prefs.openAsPopUp)
                }
            }
        }
    }

    /** Open the dock app at [index], as a pop-up (with the grow-from-icon card) or full screen. */
    private fun launchApp(index: Int, asPopUp: Boolean) {
        // One tap = one launch, even if the touch is delivered twice.
        val now = SystemClock.uptimeMillis()
        if (now - lastLaunchAt < 700) return
        lastLaunchAt = now
        val app = apps.getOrNull(index) ?: return
        // Get the dock out of the way at once so its closing animation doesn't
        // play on top of the app's opening animation.
        // Opening animation: a card grows from this icon to the pop-up's spot.
        if (asPopUp) {
            val icon = bar.iconRect(index)
            val loc = IntArray(2).also { bar.getLocationOnScreen(it) }
            icon.offset(loc[0], loc[1])
            val pkg = app.packageName
            val glyph = bar.apps.getOrNull(index)
            val colour = shim.launchColour(app)
            val ready = { Shiz.tasks()?.any { it.pkg == pkg && it.visible } ?: false }
            collapseInstantly()
            // With Shizuku, always hide the launcher's wallpaper jump behind a snapshot.
            if (Shiz.service != null) {
                // Snapshot first (about 0.1 s, after the bar has redrawn collapsed).
                bar.postOnAnimation {
                    snapWorker.execute {
                        val still = Shiz.captureScreen()
                        bar.post {
                            shim.play(icon, glyph, colour, still, ready)
                            bar.postDelayed({ Apps.launch(ctx, app, true, index) }, LaunchShim.LAUNCH_DELAY_MS)
                        }
                    }
                }
            } else {
                shim.play(icon, glyph, colour, null, ready)
                // Start the app when the card has (almost) finished growing, so the
                // pop-up never peeks out from behind a card that is still small.
                bar.postDelayed({ Apps.launch(ctx, app, true, index) }, LaunchShim.LAUNCH_DELAY_MS)
            }
        } else {
            collapseInstantly()
            Apps.launch(ctx, app, false, index)
        }
    }

    /** Long-press: close the app for real (background process) and clear its red dot. */
    private fun closeApp(index: Int) {
        val app = apps.getOrNull(index) ?: return
        bar.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        Apps.close(ctx, app.packageName)
        bar.animateClosing(index) { refreshRunning() }
    }

    private val shim by lazy { LaunchShim(ctx, windowType) }
    private val snapWorker = java.util.concurrent.Executors.newSingleThreadExecutor()

    private var dragStartX = 0f

    private fun startDrag() {
        // While dragging the sliver floats free: shadow room on both sides, rounded all round.
        val w = (bar.collapsedW + 2 * bar.pad).roundToInt()
        dragStartX = if (prefs.onLeft) downWinX.toFloat() else downWinX - bar.pad
        params.width = w
        bar.dragging = true
        update()
    }

    private fun endDrag() {
        val s = screen()
        val centerX = params.x + params.width / 2f
        val left = centerX < s.w / 2f
        val sliverTop = params.y + bar.pad
        prefs.onLeft = left
        prefs.centerYFraction = (sliverTop + bar.collapsedH / 2f) / s.h

        val finalW = (bar.collapsedW + bar.pad).roundToInt()
        val targetX = if (left) 0 else s.w - finalW
        // Keep the visible sliver still while switching to the edge-docked window shape.
        val fromX = params.x + if (left) bar.pad.roundToInt() else 0
        bar.dragging = false
        bar.onLeft = left
        params.width = finalW
        params.x = fromX
        params.y = (collapsedTop(s) - bar.pad).roundToInt()
        update()

        animator?.cancel()
        animator = ValueAnimator.ofInt(fromX, targetX).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                params.x = it.animatedValue as Int
                update()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { layoutCollapsed() }
            })
            start()
        }
    }

    /**
     * One-time: Android used to push the bar down by the status bar, so its saved place was off by
     * that much. See where it really is, save that, and stop the pushing; the bar stays put.
     */
    private fun measureFromTop() {
        bar.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                bar.viewTreeObserver.removeOnPreDrawListener(this)
                val pushed = IntArray(2).also { bar.getLocationOnScreen(it) }[1] - params.y
                prefs.centerYFraction += pushed.toFloat() / screen().h
                prefs.measuredFromTop = true
                params.fitInsetsTypes = 0
                bar.post { relayout() }
                return true
            }
        })
    }

    // Last, so every property above is initialised before the window goes up.
    init {
        prefs.migrateGraphiteOpacity()
        prefs.migrateRows()
        Shiz.init(ctx)
        Shiz.connectIfAllowed()
        // Use the app's dark theme for the overlay. With the service's default (light) theme the
        // system's "force invert" feature treated the bar as a light app and inverted its colours,
        // so a white bar came out near-black.
        bar = BarView(android.view.ContextThemeWrapper(ctx, R.style.Theme_Cameo))
        bar.onLeft = prefs.onLeft
        params = WindowManager.LayoutParams(
            1, 1,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            title = "Cameo"
            windowAnimations = 0
            // Place the window by the whole screen, not by what the system bars leave of it.
            if (prefs.measuredFromTop) fitInsetsTypes = 0
        }
        disableMoveAnimation(params)
        try {
            android.app.WallpaperManager.getInstance(ctx)
                .addOnColorsChangedListener(wallpaperListener, android.os.Handler(android.os.Looper.getMainLooper()))
        } catch (_: Exception) {}
        setupTouch()
        loadApps()
        layoutCollapsed()
        attached = try {
            wm.addView(bar, params)
            true
        } catch (_: Exception) {
            false
        }
        if (attached) {
            current = this
            if (!prefs.measuredFromTop) measureFromTop()
        }
    }

    companion object {
        /** The bar on screen, whichever service hosts it. Main thread only. */
        @SuppressLint("StaticFieldLeak") // cleared in destroy()
        private var current: BarController? = null

        fun reposition() {
            current?.reposition()
        }

        /** Top and bottom on screen; [width] is how far an open column reaches in from the edge, else 0. */
        class Footprint(val top: Float, val bottom: Float, val width: Float)

        /** Where the bar is, or null if it isn't showing. */
        fun footprint() = current?.footprint()

        /** Set while the position tool is open; called when the dock opens or closes. */
        var placing: (() -> Unit)? = null
            set(value) {
                field = value
                if (value == null) current?.collapse()
            }
    }
}
