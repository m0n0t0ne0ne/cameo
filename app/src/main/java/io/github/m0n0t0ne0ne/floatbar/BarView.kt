package io.github.m0n0t0ne0ne.floatbar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/**
 * Draws the bar in all its states. The service owns the window and the gestures; this view only
 * paints the current state and answers hit tests. Three shapes ([shape], a Prefs.SHAPE_* key),
 * all coloured by [style]:
 *
 * Classic: collapsed 11 x 69dp sliver with 5 dots, edge side square; open, a 64dp dock with a
 * 3 x 3 settings dot grid on top.
 *
 * Meniscus: melts out of the screen edge through two concave fillets, like a drop of liquid on
 * glass. Collapsed, a 12dp bump with 3 dots; open, a 2 x 2 settings grid whose edge-side dot is red.
 *
 * Capsule: floats 6dp off the edge as a full stadium. Collapsed, a small 8 x 44dp pill with one red
 * dot (the touch area stays as big as the other shapes'); open, a settings button the size of an
 * app icon at the top, every circle concentric with the capsule's rounded ends.
 *
 * Any number of 44dp round app icons follow the settings control; the dock scrolls if the screen
 * is too short. With more than [lineBreakAfter] apps the dock holds two lines of icons, filled in
 * pairs across it, an odd last icon centred; the Capsule's settings button then becomes a pill
 * across both lines. With [horizontal] the dock opens as a row instead, growing in from the screen edge,
 * and scrolls sideways. While dragged, Meniscus and Capsule let go of the edge as a free pill.
 */
class BarView(context: Context) : View(context) {

    private val dp = resources.displayMetrics.density
    fun dp(v: Float) = v * dp

    // ---- Shape ----
    var shape = Prefs.SHAPE_CLASSIC
        set(value) { field = value; invalidate() }
    private val isMeniscus get() = shape == Prefs.SHAPE_MENISCUS
    private val isCapsule get() = shape == Prefs.SHAPE_CAPSULE

    // ---- Geometry in dp (spec) ----
    val collapsedW get() = when {
        isMeniscus -> dp(12f)
        isCapsule -> dp(CAPSULE_GAP + CAPSULE_PILL_W)
        else -> dp(11f)
    }
    val collapsedH get() = dp(69f)

    /** More than this many apps and the open dock holds two lines of icons. */
    var lineBreakAfter = Prefs.LINE_BREAK_NEVER
        set(value) { field = value; invalidate() }

    /** Whether a dock with [n] apps uses two lines. */
    fun twoLines(n: Int = apps.size) = lineBreakAfter != Prefs.LINE_BREAK_NEVER && n > lineBreakAfter

    /** Extra thickness the second line adds. */
    private fun extraLine(n: Int) = if (twoLines(n)) dp(ICON + ICON_GAP) else 0f

    /** Icon slots along the dock: one per app, or one per pair on two lines. */
    private fun steps(n: Int) = if (twoLines(n)) (n + 1) / 2 else n

    /** Width of the open column with [n] apps. */
    fun expandedW(n: Int) = extraLine(n) +
        if (isCapsule) dp(CAPSULE_GAP + CAPSULE_SIDE + ICON + CAPSULE_SIDE) else dp(10f + ICON + 10f)
    val pad get() = dp(6f) // room for the shadow on the non-edge sides

    /** Space above the settings control, its height, the space below it, and the space under the last icon (dp). */
    private val settingsInset get() = when {
        isMeniscus -> FILLET_OPEN + 12f
        isCapsule -> CAPSULE_SIDE
        else -> 15f
    }
    private val settingsH get() = when {
        isMeniscus -> 16f
        isCapsule -> ICON
        else -> 23f
    }
    /** Length of the settings control along the dock: the Capsule's turns into a short pill on two lines. */
    private fun settingsLen(n: Int = apps.size) = if (isCapsule && twoLines(n)) CAPSULE_SETTINGS_PILL else settingsH
    private val settingsGap get() = if (isMeniscus) 10f else 8f
    private val bottomInset get() = when {
        isMeniscus -> FILLET_OPEN + 10f
        isCapsule -> CAPSULE_SIDE
        else -> 15f
    }

    /**
     * Open as a row instead of a column: the dock grows inward from the screen edge, settings
     * control at the edge end. Everything below is laid out along the dock's length, which runs
     * down the column, or away from the edge along the row.
     */
    var horizontal = false
        set(value) { field = value; invalidate() }

    /** The open row's height with [n] apps: its icon lines plus padding (the Meniscus also needs room for its fillets). */
    fun rowThickness(n: Int) = extraLine(n) + when {
        isMeniscus -> dp(2 * FILLET_OPEN + 8f + ICON + 8f)
        isCapsule -> dp(CAPSULE_SIDE + ICON + CAPSULE_SIDE)
        else -> dp(10f + ICON + 10f)
    }

    /** Distance from the dock's start to the settings control; a floating capsule row starts past its gap. */
    private val leadInset get() = dp(settingsInset + if (horizontal && isCapsule) CAPSULE_GAP else 0f)

    /** Full length of the open dock with [n] icons. */
    fun openLength(n: Int) = steps(n).let { k ->
        leadInset + dp(settingsLen(n) + (if (k > 0) settingsGap + k * ICON + (k - 1) * ICON_GAP else 0f) + bottomInset)
    }

    /** Longest the open dock may be on this screen; set by the service. */
    var maxLength = Float.MAX_VALUE

    /** Length the open dock is actually drawn at: its full length, or the screen's if that is less. */
    fun shownLength(n: Int) = minOf(openLength(n), maxLength)

    /** Width and height of the fully open dock. */
    fun openW(n: Int) = if (horizontal) shownLength(n) else expandedW(n)
    fun openH(n: Int) = if (horizontal) rowThickness(n) else shownLength(n)

    /** How far the icons can scroll when the dock doesn't fit (0 when it does). */
    val maxScroll get() = (openLength(apps.size) - shownLength(apps.size)).coerceAtLeast(0f)

    /** Current scroll of the icon column, in px. */
    var scroll = 0f
        set(value) { field = value.coerceIn(0f, maxScroll); invalidate() }

    // ---- State, set by the service ----
    var onLeft = false
    var progress = 0f
        set(value) { field = value; invalidate() }
    var dragging = false
        set(value) { field = value; invalidate() }
    var collapsedTop = 0f
    var expandedTop = 0f
    var apps: List<Bitmap?> = emptyList()
        set(value) { field = value; invalidate() }
    var running: List<Boolean> = emptyList()
        set(value) { field = value; invalidate() }
    var style = BarStyle(
        fill = Color.parseColor("#B3000000"),
        dot = Color.parseColor("#E8E8E8"),
        accent = Color.parseColor("#D71921"),
        outline = Color.parseColor("#26FFFFFF"),
    )
        set(value) { field = value; invalidate() }

    // Long-press close feedback: the icon shrinks and fades, then comes back without its dot.
    private var closingIndex = -1
    private var closingT = 0f

    fun animateClosing(index: Int, end: () -> Unit) {
        closingIndex = index
        android.animation.ValueAnimator.ofFloat(0f, 1f, 0f).apply {
            duration = 360
            addUpdateListener { closingT = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    closingIndex = -1; closingT = 0f; end(); invalidate()
                }
            })
            start()
        }
    }

    // ---- Paints ----
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B3000000")
        style = Paint.Style.FILL
    }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.TRANSPARENT
        style = Paint.Style.FILL
        setShadowLayer(dp(3f), 0f, dp(1f), Color.parseColor("#59000000"))
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val red get() = style.accent
    private val white get() = style.dot
    private val runningRed = Color.parseColor("#D71921")

    private val path = Path()
    private val rect = RectF()
    private val body = RectF()
    private val cell = RectF()
    private val radii = FloatArray(8)

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    /** Current bar rectangle (without the hidden edge-side extension). */
    fun barRect(out: RectF): RectF {
        val p = progress
        val w = lerp(collapsedW, openW(apps.size), p)
        val h = lerp(collapsedH, openH(apps.size), p)
        val top = lerp(collapsedTop, expandedTop, p)
        val left = when {
            dragging -> pad
            onLeft -> 0f
            else -> width - w
        }
        out.set(left, top, left + w, top + h)
        return out
    }

    /** Distance along the dock to the first app icon. */
    private val iconsStart get() = leadInset + dp(settingsLen() + settingsGap)

    /** Where app [i] starts along the dock (before scrolling). */
    private fun iconAlong(i: Int) = iconsStart + (if (twoLines()) i / 2 else i) * dp(ICON + ICON_GAP)

    /**
     * App [i]'s offset across the dock from its centre line: on two lines the pair sits either
     * side of it, first app left or on top; an odd last app stays centred.
     */
    private fun iconAcross(i: Int): Float {
        val n = apps.size
        if (!twoLines(n) || (n % 2 == 1 && i == n - 1)) return 0f
        return (if (i % 2 == 0) -0.5f else 0.5f) * dp(ICON + ICON_GAP)
    }

    /** Position of ([x], [y]) across the dock. */
    private fun across(x: Float, y: Float) = if (horizontal) y else x

    /** How long the bar box [r] currently is along the dock. */
    private fun extent(r: RectF) = if (horizontal) r.width() else r.height()

    /** Distance of ([x], [y]) along the dock from its start (its top, or the screen edge). */
    private fun along(r: RectF, x: Float, y: Float) = when {
        !horizontal -> y - r.top
        onLeft -> x - r.left
        else -> r.right - x
    }

    /** The box from [d1] to [d2] along the dock and from [c1] to [c2] across it. */
    private fun place(r: RectF, d1: Float, d2: Float, c1: Float, c2: Float, out: RectF): RectF {
        when {
            !horizontal -> out.set(c1, r.top + d1, c2, r.top + d2)
            onLeft -> out.set(r.left + d1, c1, r.left + d2, c2)
            else -> out.set(r.right - d2, c1, r.right - d1, c2)
        }
        return out
    }

    /** Centre line of the open dock's content, across its length. */
    private fun crossCenter(r: RectF) = if (horizontal) r.centerY() else contentCx(r)

    /** The capsule's visible body inside [r]: the bar box minus the gap to the screen edge. */
    private fun capsuleBody(r: RectF, out: RectF): RectF {
        val gap = dp(CAPSULE_GAP)
        if (onLeft && !dragging) out.set(r.left + gap, r.top, r.right, r.bottom)
        else out.set(r.left, r.top, r.right - gap, r.bottom)
        return out
    }

    /** Centre line of the icons and dots. */
    private fun contentCx(r: RectF) = if (isCapsule) capsuleBody(r, body).centerX() else r.centerX()

    // ------------------------------------------------------------ outlines

    private fun buildClassic(p: Float) {
        // Corner radii: rounded on the screen-facing side, square on the edge side.
        val inner: Float
        val edge: Float
        if (dragging) {
            inner = dp(8f); edge = dp(8f)
        } else {
            inner = minOf(lerp(dp(5f), dp(ICON / 2f + 10f), p), rect.width() / 2f, rect.height() / 2f)
            edge = 0f
        }
        val (tl, tr, br, bl) = if (onLeft) listOf(edge, inner, inner, edge) else listOf(inner, edge, edge, inner)
        radii[0] = tl; radii[1] = tl; radii[2] = tr; radii[3] = tr
        radii[4] = br; radii[5] = br; radii[6] = bl; radii[7] = bl

        // Push the edge side just past the screen so its outline is hidden while collapsed;
        // when fully open the outline shows on all four sides.
        val ext = if (dragging) 0f else (1f - p) * dp(2f)
        val drawRect = RectF(rect)
        if (!dragging) {
            if (onLeft) drawRect.left -= ext else drawRect.right += ext
        }
        val half = stroke.strokeWidth / 2f
        drawRect.inset(half, half)
        path.reset()
        path.addRoundRect(drawRect, radii, Path.Direction.CW)
    }

    /**
     * Meniscus outline. Points are given as d = distance from the screen edge at [edgeX] and y,
     * and mirrored by [sign] for whichever side the bar sits on. [w] body width, [fillet] how far
     * the concave fillets run along the edge, [reach] how far they reach out from it, [corner] the
     * convex corners on the screen side.
     */
    private fun buildMeniscus(top: Float, bottom: Float, edgeX: Float, sign: Float, w: Float, fillet: Float, reach: Float, corner: Float) {
        fun x(d: Float) = edgeX - sign * d
        val k = 0.5523f // cubic approximation of a quarter ellipse
        val bTop = top + fillet
        val bBottom = bottom - fillet
        path.reset()
        path.moveTo(x(0f), top)
        // Top fillet: concave, from the edge out into the body's top side.
        path.cubicTo(x(0f), top + fillet * k, x(reach - reach * k), bTop, x(reach), bTop)
        path.lineTo(x(w - corner), bTop)
        path.cubicTo(x(w - corner + corner * k), bTop, x(w), bTop + corner - corner * k, x(w), bTop + corner)
        path.lineTo(x(w), bBottom - corner)
        path.cubicTo(x(w), bBottom - corner + corner * k, x(w - corner + corner * k), bBottom, x(w - corner), bBottom)
        path.lineTo(x(reach), bBottom)
        // Bottom fillet, back into the edge.
        path.cubicTo(x(reach - reach * k), bBottom, x(0f), bottom - fillet * k, x(0f), bottom)
        path.close()
    }

    private fun buildMeniscus(p: Float) {
        val half = stroke.strokeWidth / 2f
        if (dragging) {
            // Let go of the edge: a free pill the size of the docked body.
            val f = dp(FILLET_CLOSED)
            body.set(rect.left, rect.top + f, rect.right, rect.bottom - f)
            body.inset(half, half)
            path.reset()
            path.addRoundRect(body, body.width() / 2f, body.width() / 2f, Path.Direction.CW)
            return
        }
        val fillet = lerp(dp(FILLET_CLOSED), dp(FILLET_OPEN), p)
        val reach = lerp(dp(REACH_CLOSED), dp(REACH_OPEN), p)
        // The edge side sits just past the screen, so the outline never runs along it.
        val ext = dp(2f)
        val w = rect.width() + ext - half
        // Also no rounder than half the body's height, which matters for the short open row.
        val corner = minOf(
            lerp(dp(CORNER_CLOSED), dp(CORNER_OPEN), p), w - reach - ext,
            (rect.height() - 2 * fillet - 2 * half) / 2f,
        )
        val edgeX = if (onLeft) rect.left - ext else rect.right + ext
        val sign = if (onLeft) -1f else 1f
        buildMeniscus(rect.top + half, rect.bottom - half, edgeX, sign, w, fillet, reach + ext, corner)
    }

    private fun buildCapsule(p: Float) {
        capsuleBody(rect, body)
        // Collapsed, the pill is shorter than its touch area; it grows to the full dock.
        val v = (1f - p) * (rect.height() - dp(CAPSULE_PILL_H)).coerceAtLeast(0f) / 2f
        body.top += v
        body.bottom -= v
        val half = stroke.strokeWidth / 2f
        body.inset(half, half)
        // On two lines the ends are rounded only as far as the settings pill, which stays concentric.
        val cap = if (twoLines()) dp(CAPSULE_SIDE + CAPSULE_SETTINGS_PILL / 2f) else Float.MAX_VALUE
        val r = minOf(body.width() / 2f, body.height() / 2f, cap)
        path.reset()
        path.addRoundRect(body, r, r, Path.Direction.CW)
    }

    // --------------------------------------------------------------- draw

    override fun onDraw(canvas: Canvas) {
        val p = progress
        barRect(rect)
        when {
            isMeniscus -> buildMeniscus(p)
            isCapsule -> buildCapsule(p)
            else -> buildClassic(p)
        }

        fill.color = style.fill
        canvas.drawPath(path, shadow)
        canvas.drawPath(path, fill)
        // A transparent outline means it's switched off, including the grey one while dragging.
        if (Color.alpha(style.outline) > 0) {
            stroke.color = if (dragging) Color.parseColor("#777777") else style.outline
            canvas.drawPath(path, stroke)
        }

        canvas.save()
        canvas.clipPath(path)
        val cx = contentCx(rect)

        // Collapsed content: classic 5 dots, meniscus 3, capsule a single red one; middle red.
        val collapsedAlpha = ((1f - p * 2.5f).coerceIn(0f, 1f) * 255).toInt()
        if (collapsedAlpha > 0) {
            val cy = rect.centerY()
            val (n, r, step) = when {
                isMeniscus -> Triple(1, dp(1.6f), dp(8f))
                isCapsule -> Triple(0, dp(1.8f), 0f)
                else -> Triple(2, dp(1.5f), dp(9f))
            }
            for (i in -n..n) {
                dot.color = if (i == 0) red else white
                dot.alpha = collapsedAlpha
                canvas.drawCircle(cx, cy + i * step, r, dot)
            }
        }

        // Expanded content, laid out at its final positions and revealed by the clip.
        val expandedAlpha = (((p - 0.4f) / 0.6f).coerceIn(0f, 1f) * 255).toInt()
        if (expandedAlpha > 0) {
            val c = crossCenter(rect)
            val sL = dp(settingsLen())
            val sC = if (isCapsule && twoLines()) dp(2 * ICON + ICON_GAP) else sL
            place(rect, leadInset, leadInset + sL, c - sC / 2f, c + sC / 2f, cell)
            drawSettings(canvas, cell, expandedAlpha)
            if (maxScroll > 0f) {
                // Only when the dock is longer than the screen: the icons scroll under the settings control.
                place(rect, leadInset + dp(settingsLen() + settingsGap / 2f), extent(rect) - dp(bottomInset / 2f), 0f, 0f, cell)
                if (horizontal) canvas.clipRect(cell.left, rect.top, cell.right, rect.bottom)
                else canvas.clipRect(rect.left, cell.top, rect.right, cell.bottom)
            }
            val size = dp(ICON)
            apps.forEachIndexed { i, bmp ->
                val d = iconAlong(i) - scroll
                val a = c + iconAcross(i)
                place(rect, d, d + size, a - size / 2f, a + size / 2f, cell)
                val shrink = if (i == closingIndex) closingT * size * 0.18f else 0f
                bmpPaint.alpha = if (i == closingIndex) (expandedAlpha * (1f - 0.6f * closingT)).toInt() else expandedAlpha
                if (bmp != null) {
                    canvas.drawBitmap(bmp, null, RectF(cell).apply { inset(shrink, shrink) }, bmpPaint)
                } else {
                    dot.color = Color.parseColor("#2A2A2A"); dot.alpha = expandedAlpha
                    canvas.drawCircle(cell.centerX(), cell.centerY(), size / 2f, dot)
                }
                if (running.getOrElse(i) { false }) {
                    val rx = cell.right - dp(4f)
                    val ry = cell.top + dp(4f)
                    dot.color = Color.BLACK; dot.alpha = expandedAlpha
                    canvas.drawCircle(rx, ry, dp(6f), dot)
                    dot.color = runningRed; dot.alpha = expandedAlpha
                    canvas.drawCircle(rx, ry, dp(4f), dot)
                }
            }
        }
        canvas.restore()
    }

    /** The settings control, filling [box]. */
    private fun drawSettings(canvas: Canvas, box: RectF, alpha: Int) {
        val cx = box.centerX()
        val cy = box.centerY()
        when {
            isMeniscus -> {
                // 2 x 2 grid; the top dot nearest the screen edge is red.
                val cell = dp(8f)
                val edgeCol = if (onLeft) 0 else 1
                for (row in 0..1) for (col in 0..1) {
                    dot.color = if (row == 0 && col == edgeCol) red else white
                    dot.alpha = alpha
                    canvas.drawCircle(cx + (col - 0.5f) * cell, cy + (row - 0.5f) * cell, dp(2.2f), dot)
                }
            }
            isCapsule -> {
                // An app-sized button, or a pill across both lines: faint, with a red dot.
                dot.color = white
                dot.alpha = (alpha * 0.12f).toInt()
                val r = minOf(box.width(), box.height()) / 2f
                canvas.drawRoundRect(box, r, r, dot)
                dot.color = red; dot.alpha = alpha
                canvas.drawCircle(cx, cy, dp(4f), dot)
            }
            else -> {
                // 3 x 3 grid, centre red.
                val cell = dp(5f + 4f)
                for (row in -1..1) for (col in -1..1) {
                    dot.color = if (row == 0 && col == 0) red else white
                    dot.alpha = alpha
                    canvas.drawCircle(cx + col * cell, cy + row * cell, dp(2.5f), dot)
                }
            }
        }
    }

    companion object {
        /** App icon circle size in the open dock, and the space between icons (dp). */
        const val ICON = 44f
        const val ICON_GAP = 8f

        // Meniscus: the concave fillets where the bar meets the edge (length along it, reach
        // out of it) and the convex corners on the screen side (dp).
        const val FILLET_CLOSED = 13f
        const val FILLET_OPEN = 14f
        const val REACH_CLOSED = 5f
        const val REACH_OPEN = 14f
        const val CORNER_CLOSED = 6f
        const val CORNER_OPEN = 26f

        // Capsule: distance from the screen edge, the collapsed pill's size, and the padding
        // around the icons (dp).
        const val CAPSULE_GAP = 6f
        const val CAPSULE_PILL_W = 8f
        const val CAPSULE_PILL_H = 44f
        const val CAPSULE_SIDE = 7f
        /** The Capsule's settings pill on two lines: its length along the dock (dp). */
        const val CAPSULE_SETTINGS_PILL = 28f
    }

    /** Where app icon [index] is drawn in the fully open dock, in view coordinates. */
    fun iconRect(index: Int): android.graphics.Rect {
        val saved = progress
        progress = 1f
        barRect(rect)
        progress = saved
        val size = dp(ICON)
        val d = iconAlong(index) - scroll
        val c = crossCenter(rect) + iconAcross(index)
        place(rect, d, d + size, c - size / 2f, c + size / 2f, cell)
        return android.graphics.Rect(cell.left.toInt(), cell.top.toInt(), cell.right.toInt(), cell.bottom.toInt())
    }

    /** Result of a tap on the open dock. */
    sealed interface Hit {
        object Outside : Hit
        object Empty : Hit
        object Settings : Hit
        data class App(val index: Int) : Hit
    }

    fun hitTest(x: Float, y: Float): Hit {
        barRect(rect)
        if (!rect.contains(x, y)) return Hit.Outside
        val d = along(rect, x, y)
        val sStart = leadInset
        // Generous targets: the full thickness of the dock.
        if (d >= sStart - dp(8f) && d <= sStart + dp(settingsLen() + 3f)) return Hit.Settings
        if (maxScroll > 0f && (d < sStart + dp(settingsLen() + settingsGap / 2f) || d > extent(rect) - dp(bottomInset / 2f))) return Hit.Empty
        // On two lines each app owns its half of the thickness; a centred one, all of it.
        val a = across(x, y) - crossCenter(rect)
        for (i in apps.indices) {
            val start = iconAlong(i) - scroll
            if (d < start - dp(4f) || d > start + dp(ICON + 4f)) continue
            val off = iconAcross(i)
            if (off == 0f || (a < 0f) == (off < 0f)) return Hit.App(i)
        }
        return Hit.Empty
    }
}
