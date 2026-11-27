package io.jcz.predestination.exo

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView

/** Keeps artwork stationary when the OSD opens; reserves space for music information below. */
internal class MusicStage(context: Context, background: View, artwork: View) : FrameLayout(context) {
    private val rows = mutableListOf<TextView>()
    private val lineGap = dp(18)
    private fun textHeight(row: TextView): Int =
        kotlin.math.ceil((row.paint.fontMetrics.descent - row.paint.fontMetrics.ascent).toDouble()).toInt()
    private var lyrics = EmbeddedLyrics(emptyList())
    private var positionMs = 0L
    private var skipNextAnimation = false
    private var scrollAnimator: android.animation.ValueAnimator? = null
    private val colorEvaluator = android.animation.ArgbEvaluator()
    private var animationProgress = 1f
    private val lyricColumn = object : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
            for (row in rows) {
                row.measure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            }
            transition(animationProgress)
        }
    }.apply { visibility = GONE }
    private val lyricStatus = TextView(context).apply {
        gravity = Gravity.CENTER
        textSize = 19f
        setTextColor(context.getColor(R.color.player_text_secondary))
        setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
        visibility = GONE
    }

    fun showLyricStatus(text: String?) {
        lyricStatus.text = text.orEmpty()
        lyricStatus.visibility = if (split && text != null) VISIBLE else GONE
        lyricColumn.visibility = if (split && text == null) VISIBLE else GONE
    }

    var split = false
        set(value) {
            if (field == value) return
            field = value
            setBackgroundResource(if (value) R.drawable.music_gradient else 0)
            resetScroll()
            showLyricStatus(lyricStatus.text.toString().takeIf { it.isNotEmpty() })
            requestLayout()
        }

    init {
        addView(background, LayoutParams(-1, -1))
        addView(artwork, LayoutParams(-1, -1))
        addView(lyricColumn, LayoutParams(-1, -1))
        addView(lyricStatus, LayoutParams(-1, -1))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    fun updateLyrics(value: EmbeddedLyrics, position: Long) {
        val previousIndex = lyrics.indexAt(positionMs)
        val nextIndex = value.indexAt(position)
        val sameTrack = value === lyrics
        val animate = !skipNextAnimation && sameTrack && nextIndex == previousIndex + 1 &&
            position - positionMs in 0..1000 && split && isShown && rows.isNotEmpty()
        val changed = !sameTrack || previousIndex != nextIndex
        if (changed || skipNextAnimation) resetScroll()
        lyrics = value
        positionMs = position
        skipNextAnimation = false
        if (changed) {
            refreshText()
            transition(1f)
        }
        if (animate) {
            // New rows start one line below their final position, preserving their old screen positions.
            transition(0f)
            scrollAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 500
                interpolator = android.view.animation.DecelerateInterpolator()
                addUpdateListener { transition(it.animatedValue as Float) }
                start()
            }
        }
    }

    fun skipAnimation() {
        skipNextAnimation = true
        resetScroll()
    }

    private fun resetScroll() {
        scrollAnimator?.cancel()
        scrollAnimator = null
        transition(1f)
    }

    private fun transition(progress: Float) {
        animationProgress = progress
        val middle = rows.size / 2
        var top = 0f
        var previousCenter = 0f
        var currentCenter = 0f
        rows.forEachIndexed { index, row ->
            val emphasis = when (index) {
                middle -> progress
                middle - 1 -> 1f - progress
                else -> 0f
            }
            val scale = 0.8f + 0.2f * emphasis
            row.pivotX = columnWidth / 2f
            row.pivotY = 0f
            row.scaleX = scale
            row.scaleY = scale
            row.alpha = 0.7f + 0.3f * emphasis
            row.setTextColor(colorEvaluator.evaluate(emphasis,
                context.getColor(R.color.player_text_secondary), Color.WHITE) as Int)
            row.translationY = top
            val height = row.measuredHeight * scale
            if (index == middle - 1) previousCenter = top + height / 2
            if (index == middle) currentCenter = top + height / 2
            top += height + lineGap
        }
        val anchor = if (middle == 0) currentCenter else
            previousCenter + (currentCenter - previousCenter) * progress
        val offset = columnHeight / 2f - anchor
        rows.forEach { it.translationY += offset }
    }

    override fun onDetachedFromWindow() {
        resetScroll()
        super.onDetachedFromWindow()
    }

    private fun refreshText() {
        if (rows.isEmpty()) return
        val lines = lyrics.window(positionMs, rows.size / 2)
        rows.forEachIndexed { index, row ->
            val text = lines[index]
            if (row.text.toString() != text) row.text = text
        }
    }

    private val rowSizing by lazy {
        val probe = TextView(context).apply { includeFontPadding = false; textSize = 25f }
        val normalHeight = (textHeight(probe) * 0.8f).toInt() + lineGap
        val extra = textHeight(probe) + lineGap - normalHeight
        normalHeight to extra
    }

    private fun sizeRows(height: Int) {
        val (normalHeight, extra) = rowSizing
        val fitting = ((height - extra) / normalHeight).coerceAtLeast(1)
        val count = if (fitting % 2 == 0) fitting - 1 else fitting
        if (rows.size == count) return
        resetScroll()
        lyricColumn.removeAllViews()
        rows.clear()
        repeat(count) { index ->
            val current = index == count / 2
            val row = TextView(context).apply {
                gravity = Gravity.CENTER
                textSize = 25f
                setTextColor(if (current) Color.WHITE else context.getColor(R.color.player_text_secondary))
                alpha = if (current) 1f else 0.7f
                includeFontPadding = false
                isSingleLine = false
                setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
            }
            rows.add(row)
            lyricColumn.addView(row, LayoutParams(-1, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        }
        refreshText()
    }

    private var columnWidth = 0
    private var columnHeight = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(width, height)
        val areaHeight = if (split) (height - dp(112)).coerceAtLeast(height / 2) else height
        val padding = if (split) dp(20) else 0
        val areaWidth = if (split) width / 2 else width
        columnWidth = (areaWidth - padding * 2).coerceAtLeast(1)
        columnHeight = (areaHeight - padding * 2).coerceAtLeast(1)
        sizeRows(columnHeight)
        for (index in 0 until childCount) {
            getChildAt(index).measure(
                MeasureSpec.makeMeasureSpec((areaWidth - padding * 2).coerceAtLeast(1), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec((areaHeight - padding * 2).coerceAtLeast(1), MeasureSpec.EXACTLY))
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val padding = if (split) dp(20) else 0
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            val x = padding + if (index >= 2 && split) width / 2 else 0
            child.layout(x, padding, x + child.measuredWidth, padding + child.measuredHeight)
        }
    }
}
