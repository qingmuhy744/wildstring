package com.wildstring.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.view.InputDevice
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal val MotionEvent.pdfMouse: Boolean
    get() = isFromSource(InputDevice.SOURCE_MOUSE) || isFromSource(InputDevice.SOURCE_TOUCHPAD) ||
        getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE

/**
 * Each sheet keeps its original viewport, Ink renderer and normalized coordinates.
 * Only the paper rectangles move. A change of the sheet under the viewport centre
 * advances the small decoded window without replacing the gesture target.
 */
internal class PdfPageStrip(context: Context) : FrameLayout(context) {
    private val config = ViewConfiguration.get(context)
    private val scroller = OverScroller(context)
    private val gap = 8f * resources.displayMetrics.density
    private val views = mutableMapOf<Int, PdfPageView>()
    private var current = 0
    private var previousY = 0
    private var velocity: VelocityTracker? = null
    private var target: PdfPageView? = null
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var dragging = false
    private var stopped = false
    private var wheelScrolling = false
    private val settleWheel = Runnable { finish() }
    var enabledScroll = false
    var onPage: (Int) -> Unit = {}
    var onSettled: () -> Unit = {}
    var onBlocked: (Int) -> Unit = {}

    fun update(
        page: Int,
        loaded: Set<Int>,
        create: (Int) -> PdfPageView,
        bind: (Int, PdfPageView) -> Unit,
    ) {
        current = page
        for (index in views.keys - loaded) removeView(views.remove(index))
        for (index in loaded) {
            val child = views.getOrPut(index) { create(index).also { addView(it, -1, -1) } }
            bind(index, child)
        }
        views[page]?.let {
            val flinging = !scroller.isFinished
            if ((flinging && !it.animate) || (!enabledScroll && (flinging || wheelScrolling))) finish()
            alignNeighbours(it)
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        views[current]?.let { alignNeighbours(it) }
    }

    // Very wide pages keep their existing centred whole-page presentation.
    private val PdfPageView.margin get() = max(0f, (height - paper.height()) * .5f)

    fun alignNeighbours(page: PdfPageView) {
        if (views[current] !== page || page.paper.isEmpty) return
        val previous = views[current - 1]
        val next = views[current + 1]
        if (previous != null && !previous.paper.isEmpty) {
            val top = page.paper.top - page.margin - gap - previous.margin - previous.paper.height()
            if (previous.paper.top != top) previous.scrollToTop(top)
        }
        if (next != null && !next.paper.isEmpty) {
            val top = page.paper.bottom + page.margin + gap + next.margin
            if (next.paper.top != top) next.scrollToTop(top)
        }
    }

    private fun shift(delta: Float): Boolean {
        val page = views[current] ?: return false
        val previous = views[current - 1]?.takeUnless { it.paper.isEmpty }
        val next = views[current + 1]?.takeUnless { it.paper.isEmpty }
        val first = previous ?: page
        val last = next ?: page
        val dy = if (delta < 0) maxOf(delta, height - last.paper.bottom - last.margin).coerceAtMost(0f)
            else minOf(delta, first.margin - first.paper.top).coerceAtLeast(0f)
        if (delta < dy && next == null) onBlocked(current + 1)
        if (delta > dy && previous == null) onBlocked(current - 1)
        if (dy == 0f) return false
        page.scrollToTop(page.paper.top + dy)
        alignNeighbours(page)
        val centre = height / 2f
        val step = when {
            next != null && next.paper.top - next.margin - gap / 2 < centre -> 1
            previous != null && previous.paper.bottom + previous.margin + gap / 2 > centre -> -1
            else -> 0
        }
        if (step != 0) {
            current += step
            onPage(current)
        }
        return true
    }

    private fun finish() {
        removeCallbacks(settleWheel)
        wheelScrolling = false
        scroller.forceFinished(true)
        dragging = false
        onSettled()
    }

    override fun computeScroll() {
        if (scroller.isFinished) return
        scroller.computeScrollOffset()
        val y = scroller.currY
        val moved = y == previousY || shift((y - previousY).toFloat())
        previousY = y
        if (!moved || scroller.isFinished) finish() else postInvalidateOnAnimation()
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean =
        views.values.firstOrNull { it.paper.contains(event.x, event.y) }?.onHoverEvent(event)
            ?: super.dispatchHoverEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_SCROLL || !event.pdfMouse) {
            return super.dispatchGenericMotionEvent(event)
        }
        val page = views[current] ?: return false
        val delta = event.getAxisValue(MotionEvent.AXIS_VSCROLL) * config.scaledVerticalScrollFactor
        if (delta == 0f || dragging || target != null || !page.canScrollByWheel) return false
        page.cancelPageMotion()
        if (!enabledScroll) {
            page.scrollSinglePage(delta, event.eventTime)
            return true
        }
        // Touchpads deliver fractional deltas including their own momentum. Stop any
        // finger fling and apply each delta once, keeping the same strip until idle.
        scroller.forceFinished(true)
        shift(delta)
        wheelScrolling = true
        removeCallbacks(settleWheel)
        postDelayed(settleWheel, PDF_SCROLL_IDLE_MS)
        return true
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            if (event.pdfMouse && event.buttonState != MotionEvent.BUTTON_PRIMARY) return false
            val active = views[current] ?: return false
            stopped = !scroller.isFinished
            if (stopped || wheelScrolling) finish()
            val browsing = event.pdfMouse || event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
            val hit = if (active.selectExcerpt == null && (!browsing || active.placeSticky != null)) {
                views.entries.firstOrNull { it.value.paper.contains(event.x, event.y) }
            } else null
            target = hit?.value ?: active
            if (hit != null && hit.key != current) {
                current = hit.key
                onPage(current)
                onSettled()
            }
            downX = event.x
            downY = event.y
            lastY = downY
            if (browsing && enabledScroll && active.placeSticky == null && active.selectExcerpt == null) {
                velocity = VelocityTracker.obtain()
            }
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            if (dragging) {
                finish()
                target = views[current]
            }
            velocity?.recycle()
            velocity = null
        }
        val tracker = velocity
        tracker?.addMovement(event)
        if (tracker != null && action == MotionEvent.ACTION_MOVE && event.pointerCount == 1) {
            val dy = event.y - downY
            if (!dragging && target?.browsing == true && abs(dy) > config.scaledTouchSlop && abs(dy) > abs(event.x - downX)) {
                dragging = true
                cancelTarget(event)
            }
            if (dragging) {
                shift(event.y - lastY)
                lastY = event.y
                return true
            }
        }
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP) {
            if (dragging && tracker != null) {
                tracker.computeCurrentVelocity(1000, config.scaledMaximumFlingVelocity.toFloat())
                val speed = tracker.yVelocity.roundToInt()
                dragging = false
                if (action == MotionEvent.ACTION_UP && abs(speed) >= config.scaledMinimumFlingVelocity &&
                    views[current]?.animate == true && ValueAnimator.areAnimatorsEnabled()) {
                    previousY = 0
                    scroller.fling(0, 0, 0, speed, 0, 0, Int.MIN_VALUE, Int.MAX_VALUE)
                    postInvalidateOnAnimation()
                } else finish()
            } else if (stopped && tracker != null) cancelTarget(event)
            tracker?.recycle()
            velocity = null
        }
        target?.dispatchTouchEvent(event)
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP) target = null
        return true
    }

    private fun cancelTarget(event: MotionEvent) {
        val cancel = MotionEvent.obtain(event)
        cancel.action = MotionEvent.ACTION_CANCEL
        target?.dispatchTouchEvent(cancel)
        cancel.recycle()
        target = null
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(settleWheel)
        wheelScrolling = false
        velocity?.recycle()
        velocity = null
        scroller.forceFinished(true)
        super.onDetachedFromWindow()
    }
}
