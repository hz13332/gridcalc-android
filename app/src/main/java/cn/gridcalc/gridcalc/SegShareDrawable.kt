package cn.gridcalc.gridcalc

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable

/** 结果行「金额占比」底纹：画在行背景里（塞 MATCH_PARENT 子 View 会吃掉父级 AT_MOST 的全部剩余高度）。 */
class SegShareDrawable(
    private val share: Float,
    private val fill: Int,
    private val radius: Float
) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty || share <= 0f) return
        val w = (b.width() * share).toInt()
        if (w <= 0) return
        canvas.drawRoundRect(
            (b.right - w).toFloat(), b.top.toFloat(),
            b.right.toFloat(), b.bottom.toFloat(),
            radius, radius, paint
        )
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
    }

    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
