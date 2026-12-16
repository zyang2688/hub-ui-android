package io.github.zyang2688.hubui.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import kotlin.math.abs

/** 网页上的小悬浮按钮：点开是标签和菜单，可以拖，松手贴到左右两边。平时半透明。 */
@SuppressLint("ViewConstructor")
class Bubble(context: Context, private val app: HubApp, private val tap: () -> Unit) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private val face = ImageView(context).apply { setPadding(dp(8), dp(8), dp(8), dp(8)) }
    private var right = app.prefs.getBoolean("bubble right", true)
    private var height = app.prefs.getFloat("bubble y", 0.3f) // 在屏幕高度的几分之几
    private var downX = 0f
    private var downY = 0f
    private var startX = 0f
    private var startY = 0f
    private var moving = false
    private val rest = Runnable { face.animate().alpha(0.5f).setDuration(400) }

    init {
        // 看着 36dp，能按的地方 48dp
        addView(face, LayoutParams(dp(36), dp(36), Gravity.CENTER))
        contentDescription = "标签和菜单"
        isClickable = true
        face.alpha = 0.5f
        paint()
    }

    fun paint() {
        face.setImageResource(R.drawable.ic_hub)
        face.drawable.setTint(context.getColor(R.color.fg))
        face.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(context.getColor(R.color.card))
            setStroke(dp(1), context.getColor(R.color.line))
        }
        face.elevation = dp(3).toFloat()
    }

    /** 有事情要你处理（比如更新）时不透明一点。 */
    private fun wake() {
        removeCallbacks(rest)
        face.animate().cancel()
        face.alpha = 1f
    }

    /** 停靠时缩进屏幕边缘三分之一，少挡一点网页。 */
    private fun edge(parent: FrameLayout) = if (right) (parent.width - width + dp(18)).toFloat() else -dp(18).toFloat()

    fun place() {
        val parent = parent as? FrameLayout ?: return
        if (parent.width == 0 || moving) return
        translationX = edge(parent)
        translationY = (parent.height * height - width / 2f).coerceIn(0f, (parent.height - getHeight()).toFloat().coerceAtLeast(0f))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        systemGestureExclusionRects = listOf(Rect(0, 0, r - l, b - t)) // 贴着边，别让系统当成“返回”手势
        place()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val parent = parent as FrameLayout
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                wake()
                downX = event.rawX; downY = event.rawY
                startX = translationX; startY = translationY
                moving = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                if (!moving && maxOf(abs(dx), abs(dy)) > ViewConfiguration.get(context).scaledTouchSlop) moving = true
                if (moving) {
                    translationX = (startX + dx).coerceIn(0f, (parent.width - width).toFloat())
                    translationY = (startY + dy).coerceIn(0f, (parent.height - getHeight()).toFloat())
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (moving) {
                    right = translationX + width / 2f > parent.width / 2f
                    height = (translationY + width / 2f) / parent.height
                    app.prefs.edit().putBoolean("bubble right", right).putFloat("bubble y", height).apply()
                    animate().translationX(edge(parent)).setDuration(160)
                    moving = false
                } else if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                postDelayed(rest, 1500)
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        tap()
        return true
    }
}
