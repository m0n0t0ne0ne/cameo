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
 * Up to ten 44dp round app icons follow the settings control; the column scrolls if the screen is
 * too short. While dragged, Meniscus and Capsule let go of the edge as a free pill.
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
    val expandedW get() = if (isCapsule) dp(CAPSULE_GAP + CAPSULE_SIDE + ICON + CAPSULE_SIDE) else dp(10f + ICON + 10f)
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
    private val settingsGap get() = if (isMeniscus) 10f else 8f
    private val bottomInset get() = when {
        isMeniscus -> FILLET_OPEN + 10f
        isCapsule -> CAPSULE_SIDE
        else -> 15f
    }

    fun expandedH(n: Int) = dp(
        settingsInset + settingsH + (if (n > 0) settingsGap + n * ICON + (n - 1) * ICON_GAP else 0f) + bottomInset
    )

    /** Tallest the open dock may be on this screen; set by the service. */
    var maxExpandedH = Float.MAX_VALUE

    /** Height the open dock is actually drawn at: its full height, or the screen's if that is less. */
    fun shownExpandedH(n: Int) = minOf(expandedH(n), maxExpandedH)

    /** How far the icon column can scroll when the dock doesn't fit (0 when it does). */
    val maxScroll get() = (expandedH(apps.size) - shownExpandedH(apps.size)).coerceAtLeast(0f)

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
    private val radii = FloatArray(8)

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    /** Current bar rectangle (without the hidden edge-side extension). */
    fun barRect(out: RectF): RectF {
        val p = progress
        val w = lerp(collapsedW, expandedW, p)
        val h = lerp(collapsedH, shownExpandedH(apps.size), p)
        val top = lerp(collapsedTop, expandedTop, p)
        val left = when {
            dragging -> pad
            onLeft -> 0f
            else -> width - w
        }
        out.set(left, top, left + w, top + h)
        return out
    }

    /** Top of the settings control in the fully open dock, for a dock whose box starts at [top]. */
    private fun settingsTop(top: Float) = top + dp(settingsInset)

    /** Top of the first app icon in the fully open dock. */
    private fun iconsTop(top: Float) = settingsTop(top) + dp(settingsH + settingsGap)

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
        val corner = minOf(lerp(dp(CORNER_CLOSED), dp(CORNER_OPEN), p), w - reach - ext)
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
        val r = minOf(body.width(), body.height()) / 2f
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
            val sTop = settingsTop(rect.top)
            drawSettings(canvas, cx, sTop + dp(settingsH) / 2f, expandedAlpha)
            if (maxScroll > 0f) {
                // Only when the dock is taller than the screen: the icons scroll under the settings control.
                canvas.clipRect(
                    rect.left, sTop + dp(settingsH + settingsGap / 2f),
                    rect.right, rect.bottom - dp(bottomInset / 2f),
                )
            }
            var y = iconsTop(rect.top) - scroll
            val size = dp(ICON)
            apps.forEachIndexed { i, bmp ->
                val left = cx - size / 2f
                val shrink = if (i == closingIndex) closingT * size * 0.18f else 0f
                bmpPaint.alpha = if (i == closingIndex) (expandedAlpha * (1f - 0.6f * closingT)).toInt() else expandedAlpha
                if (bmp != null) {
                    canvas.drawBitmap(bmp, null, RectF(left + shrink, y + shrink, left + size - shrink, y + size - shrink), bmpPaint)
                } else {
                    dot.color = Color.parseColor("#2A2A2A"); dot.alpha = expandedAlpha
                    canvas.drawCircle(cx, y + size / 2f, size / 2f, dot)
                }
                if (running.getOrElse(i) { false }) {
                    val rx = left + size - dp(4f)
                    val ry = y + dp(4f)
                    dot.color = Color.BLACK; dot.alpha = expandedAlpha
                    canvas.drawCircle(rx, ry, dp(6f), dot)
                    dot.color = runningRed; dot.alpha = expandedAlpha
                    canvas.drawCircle(rx, ry, dp(4f), dot)
                }
                y += size + dp(ICON_GAP)
            }
        }
        canvas.restore()
    }

    /** The settings control, centred on ([cx], [cy]). */
    private fun drawSettings(canvas: Canvas, cx: Float, cy: Float, alpha: Int) {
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
                // An app-sized button: a faint disc with a red dot.
                dot.color = white
                dot.alpha = (alpha * 0.12f).toInt()
                canvas.drawCircle(cx, cy, dp(ICON / 2f), dot)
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
    }

    /** Where app icon [index] is drawn in the fully open dock, in view coordinates. */
    fun iconRect(index: Int): android.graphics.Rect {
        val saved = progress
        progress = 1f
        barRect(rect)
        progress = saved
        val size = dp(ICON)
        val top = iconsTop(rect.top) + index * (size + dp(ICON_GAP)) - scroll
        val left = contentCx(rect) - size / 2f
        return android.graphics.Rect(left.toInt(), top.toInt(), (left + size).toInt(), (top + size).toInt())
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
        val sTop = settingsTop(rect.top)
        // Generous targets: the full width of the dock.
        if (y >= sTop - dp(8f) && y <= sTop + dp(settingsH + 3f)) return Hit.Settings
        if (maxScroll > 0f && (y < sTop + dp(settingsH + settingsGap / 2f) || y > rect.bottom - dp(bottomInset / 2f))) return Hit.Empty
        var top = iconsTop(rect.top) - scroll
        for (i in apps.indices) {
            if (y >= top - dp(4f) && y <= top + dp(ICON + 4f)) return Hit.App(i)
            top += dp(ICON + ICON_GAP)
        }
        return Hit.Empty
    }
}
