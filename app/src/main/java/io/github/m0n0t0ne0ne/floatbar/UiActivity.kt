package io.github.m0n0t0ne0ne.floatbar

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt

/** Width of the titles left of their controls (dp). */
private const val TITLE_W = 96f

/** The look and the controls Cameo's own screens share. */
abstract class UiActivity : Activity() {

    // ---- Palette ----
    // Taken from the phone's own Settings app: true black behind #1B1B1C tiles, black gaps between
    // rows, and switches/sliders in the light and dark wallpaper accent (Material You).
    protected val bg = Color.BLACK
    protected val surface = Color.parseColor("#1B1B1C")
    protected val raised = Color.parseColor("#2A2A2B")
    protected val sunken = Color.BLACK
    protected val hairline = Color.BLACK
    protected val fg = Color.parseColor("#F3F0F1")
    protected val red = Color.parseColor("#D71921")
    protected val muted = Color.parseColor("#929091")
    protected val faint = Color.parseColor("#5E5D5E")
    protected val off = Color.parseColor("#3A393A")
    protected val good = Color.parseColor("#7FD18B")
    protected val accentLight by lazy { getColor(android.R.color.system_accent1_100) }
    protected val accentDark by lazy { getColor(android.R.color.system_accent1_900) }
    protected val sliderOn by lazy { getColor(android.R.color.system_accent1_200) }
    protected val sliderOff by lazy { (sliderOn and 0x00FFFFFF) or (0x4D shl 24) }

    protected fun dp(v: Float) = (v * resources.displayMetrics.density).roundToInt()

    private var lastToast: android.widget.Toast? = null

    protected fun toast(message: String) {
        lastToast?.cancel()
        lastToast = android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).also { it.show() }
    }

    protected fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    protected fun text(s: String, sp: Float, color: Int, tf: Typeface) = TextView(this).apply {
        text = s
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = tf
    }

    protected fun lp(top: Float = 0f, height: Float? = null) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        height?.let { dp(it) } ?: ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(top) }

    /** Small dot-matrix label above a card. */
    protected fun sectionTitle(title: String) = text(title, 12f, muted, Fonts.dot).apply {
        letterSpacing = 0.16f
        setPadding(dp(6f), dp(18f), 0, 0)
    }

    protected fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16f), dp(2f), dp(16f), dp(2f))
        clipToPadding = false
        background = GradientDrawable().apply { cornerRadius = dp(22f).toFloat(); setColor(surface) }
    }

    protected fun divider() = View(this).apply {
        setBackgroundColor(hairline)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)).apply {
            leftMargin = -dp(16f); rightMargin = -dp(16f)
        }
    }

    /** One setting on one line: its title, then its control. */
    protected fun line(title: String, control: View) = row().apply {
        minimumHeight = dp(54f)
        setPadding(0, dp(4f), 0, dp(4f))
        addView(text(title, 16f, fg, Fonts.sans), LinearLayout.LayoutParams(dp(TITLE_W), ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(control, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    protected fun rightAligned(v: View) = FrameLayout(this).apply {
        addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL))
    }

    /** Like [item], but with a wide button under the explanation instead of beside it. */
    protected fun stackedItem(title: String, sub: String, button: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(14f), 0, dp(16f))
        addView(text(title, 16f, fg, Fonts.sans))
        addView(text(sub, 13f, muted, Fonts.sans), lp(top = 3f))
        addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12f)
        })
    }

    /** A row: title (and a line of explanation) on the left, a control or status on the right. */
    protected fun item(title: String, sub: String?, right: View?) = row().apply {
        setPadding(0, dp(14f), 0, dp(14f))
        val texts = LinearLayout(this@UiActivity).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(text(title, 16f, fg, Fonts.sans))
        if (sub != null) texts.addView(text(sub, 13f, muted, Fonts.sans), lp(top = 3f))
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(12f) })
        if (right != null) addView(right)
    }

    /**
     * A slider from 0 to [max]: a solid 2dp track and an 18dp thumb, like the system Settings
     * sliders (the stock SeekBar fades its unfilled track). [change] gets the value and whether
     * the user moved it.
     */
    protected fun slider(max: Int, value: Int, description: String, change: (Int, Boolean) -> Unit) = SeekBar(this).apply {
        this.max = max
        progress = value
        fun line(c: Int) = GradientDrawable().apply { setColor(c); cornerRadius = dp(1f).toFloat(); setSize(0, dp(2f)) }
        progressDrawable = android.graphics.drawable.LayerDrawable(arrayOf(
            line(sliderOff),
            android.graphics.drawable.ClipDrawable(line(sliderOn), Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL),
        )).apply {
            setId(0, android.R.id.background); setId(1, android.R.id.progress)
            setLayerGravity(0, Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL)
            setLayerGravity(1, Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL)
        }
        thumb = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(sliderOn); setSize(dp(18f), dp(18f)) }
        splitTrack = false
        setPadding(dp(10f), 0, dp(10f), 0)
        contentDescription = description
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) = change(p, fromUser)
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }

    protected fun switch(onChange: (Boolean) -> Unit) = SysSwitch(this, onChange)

    protected fun status(label: String, color: Int) = row().apply {
        addView(View(this@UiActivity).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        }, LinearLayout.LayoutParams(dp(7f), dp(7f)).apply { rightMargin = dp(7f) })
        addView(text(label, 14f, color, Fonts.sans))
    }

    protected fun smallButton(label: String, onClick: () -> Unit) = text(label, 14f, fg, Fonts.sans).apply {
        gravity = Gravity.CENTER
        setPadding(dp(12f), 0, dp(12f), 0)
        isSingleLine = true
        minHeight = dp(40f) // after isSingleLine, which resets it
        background = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#33FFFFFF")),
            GradientDrawable().apply { cornerRadius = dp(18f).toFloat(); setColor(raised) },
            null,
        )
        setOnClickListener { onClick() }
    }

    protected fun primaryButton(label: String, onClick: () -> Unit) = text(label, 16f, accentDark, Fonts.dot).apply {
        gravity = Gravity.CENTER
        letterSpacing = 0.14f
        background = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#33000000")),
            GradientDrawable().apply { cornerRadius = dp(24f).toFloat(); setColor(accentLight) },
            null,
        )
        isClickable = true
        setOnClickListener { onClick() }
    }

    protected fun chevron() = text("›", 24f, faint, Fonts.sans).apply { setPadding(dp(8f), 0, 0, dp(2f)) }

    protected fun ripple(round: Boolean = false) = RippleDrawable(
        ColorStateList.valueOf(Color.parseColor("#1FFFFFFF")),
        null,
        GradientDrawable().apply {
            if (round) shape = GradientDrawable.OVAL else cornerRadius = dp(14f).toFloat()
            setColor(Color.WHITE)
        },
    )

    /**
     * A segmented control: a sunken track with one lit segment. Scrolls sideways when the options
     * don't fit (e.g. with several icon packs installed).
     */
    protected inner class Segmented(
        private val options: () -> List<Pair<String, String>>,
        private val selected: () -> String,
        private val pick: (String) -> Unit,
        /** Up to this many options share the width equally; more scroll sideways. */
        private val fitUpTo: Int = 3,
        trackColour: Int = sunken,
    ) {
        private val track = LinearLayout(this@UiActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3f), dp(3f), dp(3f), dp(3f))
            background = GradientDrawable().apply { cornerRadius = dp(15f).toFloat(); setColor(trackColour) }
        }
        private val scroller = HorizontalScrollView(this@UiActivity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            addView(track, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val view: View get() = scroller

        init { render() }

        fun render() {
            track.removeAllViews()
            val opts = options()
            val fit = opts.size <= fitUpTo
            opts.forEach { (key, label) ->
                val on = key == selected()
                track.addView(text(label, 14f, if (on) accentDark else fg, Fonts.sans).apply {
                    gravity = Gravity.CENTER
                    isSingleLine = true
                    if (!fit) setPadding(dp(14f), 0, dp(14f), 0)
                    isSelected = on
                    contentDescription = label + if (on) ", selected" else ""
                    background = if (on) GradientDrawable().apply { cornerRadius = dp(12f).toFloat(); setColor(accentLight) }
                    else RippleDrawable(ColorStateList.valueOf(Color.parseColor("#1FFFFFFF")), null,
                        GradientDrawable().apply { cornerRadius = dp(12f).toFloat(); setColor(Color.WHITE) })
                    setOnClickListener {
                        if (key != selected()) { pick(key); render() }
                    }
                }, if (fit) LinearLayout.LayoutParams(0, dp(38f), 1f)
                else LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38f)))
            }
        }
    }
}

/**
 * An on/off switch drawn like the system Settings one (40×28dp): on is a light accent track with
 * a dark accent thumb on the right; off is a grey track with a card-coloured thumb on the left.
 * Setting [isChecked] calls [onChange] only when the value changes, like a platform Switch.
 */
class SysSwitch(context: Context, private val onChange: (Boolean) -> Unit) : View(context) {
    private val d = context.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val onTrack = context.getColor(android.R.color.system_accent1_100)
    private val onThumb = context.getColor(android.R.color.system_accent1_900)
    private val offTrack = Color.parseColor("#474647")
    private val offThumb = Color.parseColor("#1B1B1C")
    private var pos = 0f
    private var anim: ValueAnimator? = null

    var isChecked = false
        set(value) {
            if (field == value) return
            field = value
            anim?.cancel()
            anim = ValueAnimator.ofFloat(pos, if (value) 1f else 0f).apply {
                duration = if (isAttachedToWindow) 160 else 0
                interpolator = DecelerateInterpolator()
                addUpdateListener { pos = it.animatedValue as Float; invalidate() }
                start()
            }
            if (!isAttachedToWindow) { pos = if (value) 1f else 0f }
            onChange(value)
        }

    init {
        isClickable = true
        isFocusable = true
        setPadding((8 * d).toInt(), (8 * d).toInt(), 0, (8 * d).toInt())
        setOnClickListener { isChecked = !isChecked }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((40 * d).toInt() + paddingLeft + paddingRight, (28 * d).toInt() + paddingTop + paddingBottom)
    }

    override fun onDraw(canvas: Canvas) {
        val l = paddingLeft.toFloat(); val t = paddingTop.toFloat()
        val w = 40 * d; val h = 28 * d
        paint.color = ArgbEvaluator().evaluate(pos, offTrack, onTrack) as Int
        canvas.drawRoundRect(l, t, l + w, t + h, h / 2, h / 2, paint)
        val r = 12 * d
        val cx = l + 2 * d + r + pos * (w - 4 * d - 2 * r)
        paint.color = ArgbEvaluator().evaluate(pos, offThumb, onThumb) as Int
        canvas.drawCircle(cx, t + h / 2, r, paint)
    }

    override fun getAccessibilityClassName(): CharSequence = android.widget.Switch::class.java.name

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isCheckable = true
        info.isChecked = isChecked
    }
}
