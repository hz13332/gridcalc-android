package cn.gridcalc.gridcalc

import android.animation.Animator
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.LinearLayout


/**
 * 行情页周期切换轨道（周线/月线/季线）：药丸是单一自绘底（onDraw 画在子 View 之下），移动而不是闪跳。
 *
 * 动效取稿 motion token：滑移 180ms cubic-bezier(.2,.8,.2,1)、文字换色 150ms、按压 90/140ms 缩 0.97。
 * 阴影用 Paint.setShadowLayer（elevation 在本机 emulator 上画不出），浅色 elev_1 / 深色无。
 */
class SegTrack @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(ctx, attrs) {

    private companion object {
        const val DUR_PILL = 180L
        const val DUR_TEXT = 150L
        const val DUR_DOWN = 90L
        const val DUR_UP = 140L
        const val PRESS_SCALE = 0.97f
    }

    private val ease = PathInterpolator(0.2f, 0.8f, 0.2f, 1f)
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillPath = Path()
    private val pillRect = RectF()

    /** 药丸左边界（px，轨道坐标系）；宽度恒等于单段宽度。 */
    private var pillLeft = 0f
    private var pillWidth = 0f
    private var pendingIndex = -1
    private var havePill = false
    private var pillAnim: Animator? = null
    private val textAnims = mutableListOf<Animator>()
    private val argb = ArgbEvaluator()

    /** 无阴影（深色）时置 false；颜色由 [setPillColors] 注入，不写死主题值。 */
    private var withShadow = true

    init {
        setWillNotDraw(false)
        orientation = HORIZONTAL
    }

    fun setPillColors(pill: Int, shadow: Int, withShadow: Boolean) {
        pillPaint.color = pill
        this.withShadow = withShadow
        if (withShadow) {
            pillPaint.setShadowLayer(shadowBlur(), 0f, shadowDy(), shadow)
        } else {
            pillPaint.clearShadowLayer()
        }
        invalidate()
    }

    private fun shadowBlur(): Float = 3f * resources.displayMetrics.density
    private fun shadowDy(): Float = 1f * resources.displayMetrics.density

    /** 把药丸移到第 [index] 段；animate=false 用于首次布局（用户没触发过动作，不该有入场动画）。 */
    fun moveTo(index: Int, animate: Boolean) {
        if (index !in 0 until childCount) return
        pendingIndex = index
        val child = getChildAt(index)
        if (child.width == 0) return   // 还没布局，等 onLayout 再来一次
        val target = child.left.toFloat()
        if (!havePill) {
            pillLeft = target
            pillWidth = child.width.toFloat()
            havePill = true
            invalidate()
            return
        }
        if (!animate || pillLeft == target) {
            pillAnim?.cancel()
            pillLeft = target
            pillWidth = child.width.toFloat()
            invalidate()
            return
        }
        pillAnim?.cancel()
        val from = pillLeft
        pillAnim = ValueAnimator.ofFloat(from, target).apply {
            duration = DUR_PILL
            interpolator = ease
            addUpdateListener {
                pillLeft = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (pendingIndex >= 0) {
            val idx = pendingIndex
            pendingIndex = -1
            moveTo(idx, animate = havePill)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!havePill || pillWidth <= 0f) return
        val top = paddingTop.toFloat()
        val bottom = (height - paddingBottom).toFloat()
        if (bottom <= top) return
        pillRect.set(pillLeft, top, pillLeft + pillWidth, bottom)
        val radius = (bottom - top) / 2f
        pillPath.reset()
        pillPath.addRoundRect(pillRect, radius, radius, Path.Direction.CW)
        canvas.drawPath(pillPath, pillPaint)
    }

    /** 文字换色（150ms 交叉），字重直接切换：字重不可插值，靠换色与位移盖住跳变。 */
    fun animateTextColors(buttons: List<Button>, selected: Int, ink: Int, ink2: Int) {
        textAnims.forEach { it.cancel() }
        textAnims.clear()
        buttons.forEachIndexed { i, b ->
            val target = if (i == selected) ink else ink2
            val from = b.textColors?.defaultColor ?: ink2
            if (from == target) {
                b.setTextColor(target)
                b.setTypeface(null, if (i == selected) android.graphics.Typeface.BOLD
                else android.graphics.Typeface.NORMAL)
                return@forEachIndexed
            }
            b.setTypeface(null, if (i == selected) android.graphics.Typeface.BOLD
            else android.graphics.Typeface.NORMAL)
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = DUR_TEXT
                interpolator = ease
                addUpdateListener {
                    val f = it.animatedValue as Float
                    @Suppress("UNCHECKED_CAST")
                    b.setTextColor(argb.evaluate(f, from, target) as Int)
                }
                start()
            }
            textAnims += anim
        }
    }

    /** 按压反馈：只缩字面（底在轨道上，缩它会让药丸跟着抖）。 */
    fun attachPress(buttons: List<Button>) {
        buttons.forEach { b ->
            b.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> v.animate()
                        .scaleX(PRESS_SCALE).scaleY(PRESS_SCALE)
                        .setDuration(DUR_DOWN).setInterpolator(ease).start()
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> v.animate()
                        .scaleX(1f).scaleY(1f)
                        .setDuration(DUR_UP).setInterpolator(ease).start()
                }
                false
            }
        }
    }
}
