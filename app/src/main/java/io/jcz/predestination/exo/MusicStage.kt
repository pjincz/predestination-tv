package io.jcz.predestination.exo

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView

/** Keeps artwork stationary when the OSD opens; reserves space for music information below. */
internal class MusicStage(context: Context, private val backgroundView: View, private val artwork: View) : FrameLayout(context) {
    val footer = MusicInfo(context)
    val title = TextView(context).apply {
        textSize = 22f
        gravity = Gravity.LEFT or Gravity.CENTER_VERTICAL
        includeFontPadding = false
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        setTextColor(Color.WHITE)
        visibility = GONE
    }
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

    var audioBookMode = false
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    var split = false
        set(value) {
            if (field == value) return
            field = value
            title.visibility = if (value) VISIBLE else GONE
            setBackgroundResource(if (value) R.drawable.music_gradient else 0)
            resetScroll()
            showLyricStatus(lyricStatus.text.toString().takeIf { it.isNotEmpty() })
            requestLayout()
        }

    init {
        addView(backgroundView, LayoutParams(-1, -1))
        addView(artwork, LayoutParams(-1, -1))
        addView(lyricColumn, LayoutParams(-1, -1))
        addView(lyricStatus, LayoutParams(-1, -1))
        addView(title)
        addView(footer)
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

    private var safeLeft = 0
    private var safeRight = 0
    private var safeTop = 0
    private var safeBottom = 0
    private var stacked = false
    private var leftColumn = 0
    private val defaultMargin get() = dp(24)
    private fun contentMargin(cutout: Int) = maxOf(defaultMargin, cutout + dp(8))

    init {
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val cutout = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.displayCutout())
            if (cutout.left != safeLeft || cutout.right != safeRight || cutout.top != safeTop || cutout.bottom != safeBottom) {
                safeLeft = cutout.left
                safeRight = cutout.right
                safeTop = cutout.top
                safeBottom = cutout.bottom
                requestLayout()
            }
            insets
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(width, height)
        fun exact(value: Int) = MeasureSpec.makeMeasureSpec(value.coerceAtLeast(0), MeasureSpec.EXACTLY)
        val unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val contentWidth = (width - contentMargin(safeLeft) - contentMargin(safeRight)).coerceAtLeast(1)
        footer.measure(exact(width - 2 * defaultMargin), unspecified)
        stacked = split && height > width
        val bodyHeight = (height - footer.measuredHeight - if (stacked) safeBottom else 0).coerceAtLeast(1)
        val top = dp(8)
        val gap = dp(6)
        val side: Int
        if (stacked) {
            title.measure(exact(width - 2 * defaultMargin), unspecified)
            val available = (bodyHeight - title.measuredHeight - safeTop - 2 * top - gap).coerceAtLeast(1)
            side = minOf(contentWidth, (available * if (audioBookMode) 0.35f else 0.5f).toInt()).coerceAtLeast(1)
            columnWidth = contentWidth
            columnHeight = (available - side).coerceAtLeast(1)
        } else {
            val columnsWidth = (contentWidth - dp(16)).coerceAtLeast(2)
            leftColumn = if (audioBookMode) (columnsWidth * 0.35f).toInt().coerceAtLeast(1) else columnsWidth / 2
            title.measure(exact(leftColumn + contentMargin(safeLeft) - defaultMargin), unspecified)
            side = minOf(leftColumn, bodyHeight - top - gap - title.measuredHeight).coerceAtLeast(1)
            columnWidth = if (split) (contentWidth - leftColumn - dp(16)).coerceAtLeast(1) else width
            columnHeight = if (split) (bodyHeight - 2 * top).coerceAtLeast(1) else height
        }
        val artWidth = if (split) side else width
        val artHeight = if (split) side else height
        backgroundView.measure(exact(artWidth), exact(artHeight))
        artwork.measure(exact(artWidth), exact(artHeight))
        sizeRows(columnHeight)
        lyricColumn.measure(exact(columnWidth), exact(columnHeight))
        lyricStatus.measure(exact(columnWidth), exact(columnHeight))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        fun place(view: View, x: Int, y: Int) {
            view.layout(x, y, x + view.measuredWidth, y + view.measuredHeight)
        }
        val start = contentMargin(safeLeft)
        val footerTop = height - footer.measuredHeight - if (stacked) safeBottom else 0
        val titleTop = footerTop - title.measuredHeight
        val coverTop = if (stacked) safeTop + dp(8) else if (split) dp(8) + ((titleTop - dp(14) - artwork.measuredHeight) / 2).coerceAtLeast(0) else 0
        val coverLeft = if (stacked) start + (columnWidth - artwork.measuredWidth) / 2 else if (split) start + (leftColumn - artwork.measuredWidth) / 2 else 0
        place(backgroundView, coverLeft, coverTop)
        place(artwork, coverLeft, coverTop)
        place(title, defaultMargin, titleTop)
        val textLeft = if (stacked) start else if (split) start + leftColumn + dp(16) else 0
        val textTop = if (stacked) coverTop + artwork.measuredHeight + dp(6) else if (split) dp(8) else 0
        place(lyricColumn, textLeft, textTop)
        place(lyricStatus, textLeft, textTop)
        place(footer, defaultMargin, footerTop)
    }
}
