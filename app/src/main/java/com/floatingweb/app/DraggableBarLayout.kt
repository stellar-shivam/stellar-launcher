package com.floatingweb.app

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.hypot

class DraggableBarLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    interface DragListener {
        fun onDragStart()
        fun onDragBy(dx: Float, dy: Float)
        fun onDragEnd()
    }

    var dragListener: DragListener? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var isDragging = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                lastRawX = ev.rawX
                lastRawY = ev.rawY
                isDragging = false
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                    // Let horizontally scrollable tab strip scroll only if tabs overflow
                    val scrollableChild = findScrollableHorizontalChild(this, ev.x, ev.y)
                    val horizontalOverflow = scrollableChild != null &&
                        (scrollableChild.canScrollHorizontally(-1) ||
                            scrollableChild.canScrollHorizontally(1))
                    if (!horizontalOverflow || abs(dy) > abs(dx)) {
                        isDragging = true
                        lastRawX = ev.rawX
                        lastRawY = ev.rawY
                        dragListener?.onDragStart()
                        return true
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                lastRawX = ev.rawX
                lastRawY = ev.rawY
                isDragging = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDragging) {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        isDragging = true
                        dragListener?.onDragStart()
                    }
                }
                if (isDragging) {
                    dragListener?.onDragBy(ev.rawX - lastRawX, ev.rawY - lastRawY)
                    lastRawX = ev.rawX
                    lastRawY = ev.rawY
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    dragListener?.onDragEnd()
                    isDragging = false
                }
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun findScrollableHorizontalChild(parent: ViewGroup, x: Float, y: Float): HorizontalScrollView? {
        for (i in 0 until parent.childCount) {
            val child: View = parent.getChildAt(i)
            if (child.visibility != VISIBLE) continue
            if (x >= child.left && x <= child.right && y >= child.top && y <= child.bottom) {
                if (child is HorizontalScrollView) return child
                if (child is ViewGroup) {
                    val found = findScrollableHorizontalChild(child, x - child.left, y - child.top)
                    if (found != null) return found
                }
            }
        }
        return null
    }
}
