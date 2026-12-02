package cn.gridcalc.gridcalc

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// ---------- 行情 VPVR · 绘制层 ----------
// 照稿 `方向-B/四屏-行情页.html` + `方向-B/theme.css` 的 .ck* / .mk-prof* / .mk-line* 画。
// 涨绿跌红（--up/--down），沿用蜡烛那支色，勿翻转。
// 支撑线唯一一条、绿（--up）、实线 1.5、无标签片 —— 勿改回 colorPrimary。
// VPVR 命中档取 --accent-fill ⟹ colorAccentFill（不是 colorPrimary）；POC/VA 只算不显示。
// 价格轴网格/刻度由 SHOW_AXIS 关闭（残差 R-19）。
// 时间轴与十字是 App 自有元素（稿未画）：时间轴按可用宽算间隔，十字横吸 K 线、纵自由。
// 图已锁定：无缩放/平移，可见窗口恒为全量，单指拖动只移十字，纵向滚动交还父 ScrollView。
//   恢复缩放需同步 page_mkt.xml / MktPanel / 本类 API。

data class MktInfo(
    val ohlc: String, val chgUp: Boolean,
    val legRow: String, val poc: Double,
    val vah: Double, val val_: Double, val count: Int,
    val supShow: List<Double>,
    val o: Double = 0.0, val h: Double = 0.0,
    val l: Double = 0.0, val c: Double = 0.0,
    val vol: Double = 0.0, val tEnd: Long = 0L,
    /** `|B|` = 跳过前仍在现价下方的支撑条数（[SupSkip.below]），只给 MktPanel 做空态归因；勿用 supShow 反推。 */
    val supBelowCount: Int = 0
)

class MktView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private var all: List<KLine> = emptyList()
    private var profileInput: List<KLine>? = null
    private var profileCache: Profile? = null
    private var crossPx: Float? = null
    private var crossPy: Float? = null

    var onInfo: ((MktInfo) -> Unit)? = null

    /** 「跳过第一支撑」唯一入参（默认关）；置位后须 invalidate()，下一帧经 [SupSkip.shownPairs] 重算，不重新取数。 */
    var skipFirstSup: Boolean = false

    /** 图内现价，唯一写者是 MktPanel.renderAgg。勿改回 `ks.last().c`：破位判定须与卡头现价同一个数。0 = 未给，回落末根收盘。 */
    var curPx: Double = 0.0

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    // Canvas 画的字不吃主题 android:fontFamily，刻度/价签必须自己解析字体，否则留在 Roboto 上。
    private val interRegular: Typeface by lazy { resources.getFont(R.font.inter_regular) }

    init {
        // tnum 对齐稿 .num 的 tabular-nums：刻度/价签按列排，比例数字会左右跳动；只影响字形。
        paint.fontFeatureSettings = "tnum"
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private fun attrColor(name: String): Int {
        val id = resources.getIdentifier(name, "attr", context.packageName)
        val tv = TypedValue()
        context.theme.resolveAttribute(id, tv, true)
        return tv.data
    }

    // 图内已无压底文字；若恢复，文字色须与 MainActivity.draftOnFill() 同源（深 #0B0D13 / 浅 colorOnPrimary），勿改成 per-theme。
    /** 价格轴刻度取整、零位小数（稿 L501）；MktData.mkFmt 的两位小数不动。 */
    private fun mkFmt0(v: Double): String = "%.0f".format(v)

    fun setData(ks: List<KLine>) {
        all = ks
        profileInput = null
        profileCache = null
        // 勿改回这里清空光标：数据刷新清光标会让「行情窗口内拖不动十字」；换品种才由 MktPanel.clearForNewSymbol 清。
        redraw()
    }

    fun clear() {
        all = emptyList()
        // 换品种/清屏必须连剖面缓存一起置空，否则 onDraw 会命中旧 Profile。
        profileInput = null
        profileCache = null
        crossPx = null
        crossPy = null
        curPx = 0.0
        invalidate()
    }

    private fun redraw() {
        invalidate()
    }

    // 返回 setData() 收到的原始列表（可能含脏柱），只喂 MktData.profileOf；过滤只允许 MktData 一处。
    private fun visible(): List<KLine> = all

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                if (e.pointerCount == 1) {
                    crossPx = e.x
                    crossPy = e.y
                    redraw()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount == 1 && crossPx != null) {
                    crossPx = e.x
                    crossPy = e.y
                    redraw()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                crossPx = null
                crossPy = null
                redraw()
            }
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val raw = visible()
        if (raw.isEmpty()) return
        // 绘制集合必须与量程集合同源：K 线/cw/时间轴/十字/支撑一律走 vp.ks（算 lo/hi、rv 的同一份）。
        // 勿改成 y() 钳位（只把越界贴边画）；过滤只许在 MktData.profileOf 一处；本类不碰网络、不改请求频率。
        val vp = if (profileInput === raw && profileCache != null) {
            profileCache!!
        } else {
            MktData.profileOf(raw).also {
                profileInput = raw
                profileCache = it
            }
        }
        // 有效柱 < 3 时 vp.ks 可能为空 ⟹ 什么都不画。
        val ks = vp.ks
        if (ks.isEmpty()) return

        val W = width.toFloat()
        val H = height.toFloat()
        val m = dp(8f)
        val axH = dp(20f)
        val plotH = H - m - axH
        if (plotH <= 0) return

        // 横向几何一律走稿单位（0..380）：u = W/380，X(unit) = m + unit*u，绘制与触摸命中同源。
        // 勿引入按图宽百分比的常数：0.32 会让 K 线区只占 51%（稿 69%）。
        val u = W / 380f
        fun X(unit: Float): Float = m + unit * u
        // 稿单位→像素只乘 u，勿再乘 density：多乘一次会让白字溢出底片、落在浅色画布上读不出来。

        // 网格色 = border-strong @0.55（交接 §2.4-3.10）；画不画由 SHOW_AXIS 决定。
        val grid = attrColor("colorBorderStrong")
        // 刻度与现价虚线都是 var(--ink3) ⟹ 第三档墨色 colorFaint，不是 colorSub。
        val mut = attrColor("colorFaint")
        val tickC = mut
        val upC = attrColor("colorTeal")
        val dnC = attrColor("colorRed")
        // 支撑线复用蜡烛 upC（绿，--up），勿改回 colorPrimary；命中柱走 colorAccentFill。
        val accentFillC = attrColor("colorAccentFill")
        // 图表刻度用 Inter+tnum（稿 .mk-tick 继承 Inter）；等宽字族的落点在 FavPanel，别往这引。
        val mono = interRegular

        // Y 轴默认对数：同百分比 = 同高度，支撑间距才等于真实风险距离（线性会把长周期低价区挤平）。
        // 纵向坐标单一映射源 y()；log 只在价 > 0 有定义，区间含非正值整体退回线性，单点非正钳到下界。
        val useLog = vp.lo > 0.0 && vp.hi > 0.0 && vp.hi > vp.lo
        val lnLo = if (useLog) Math.log(vp.lo) else 0.0
        val lnSpan = if (useLog) {
            val d = Math.log(vp.hi) - lnLo
            if (d == 0.0) 1.0 else d
        } else 1.0
        fun y(p: Double): Float {
            if (useLog) {
                val v = if (p > 0.0) p else vp.lo
                return (m + plotH - ((Math.log(v) - lnLo) / lnSpan) * plotH).toFloat()
            }
            val span = if (vp.hi - vp.lo == 0.0) 1.0 else vp.hi - vp.lo
            return (m + plotH - (p - vp.lo) / span * plotH).toFloat()
        }

        // 横向分带（稿单位）：剖面 [0, 80] · 间隙 1 · K线 [81, 358] · 价格轴 [358, 380]。
        // 剖面列 = 恒定底宽 + 按量伸展（上限 77），共 80 稿单位。
        val PROF_BASE = 3f
        val PROF_VAR = 77f
        val PROF_W = PROF_BASE + PROF_VAR
        val PROF_GAP = 1f
        // 勿把 PR_U 往右推：372 会让末位日期标签被卡片右缘裁掉；开 SHOW_AXIS 要同时改回。
        val PR_U = 358f
        val chartX = X(PROF_W + PROF_GAP)    // = X(81)
        val plotRight = X(PR_U)
        if (plotRight <= chartX) { super.onDraw(c); return }

        // 380 是死的总宽：三区同分，改 PROF_BASE/PROF_VAR/PR_U 须一起动（chartX 由 PROF_W 算出）。

        // 网格线 3 条（lo/中/hi）与价格刻度 2 个（lo/hi）在稿里是两个独立循环，别合并。
        paint.style = Paint.Style.FILL

        // 网格线与价格刻度数字按用户裁定删除（偏离稿，非移植漏项）；恢复 = SHOW_AXIS 改 true。
        val SHOW_AXIS = false
        if (SHOW_AXIS) {
        paint.color = grid
        paint.alpha = 140   // 0.55 × 255 = 140（裁定 C-21）
        paint.strokeWidth = 1f
        for (i in 0..2) {
            val p = if (i == 0) vp.hi else if (i == 1) (vp.hi + vp.lo) / 2f else vp.lo
            val yy = y(p)
            c.drawLine(chartX, yy, plotRight, yy, paint)
        }
        paint.alpha = 255

        // 刻度 2 个（hi/lo）；字号 11 × u 取自稿 fontSize="11"，dp(9f) 比稿小 14%。
        paint.typeface = mono
        paint.textSize = 11f * u
        paint.textAlign = Paint.Align.RIGHT
        for (i in 0..1) {
            val p = if (i == 0) vp.hi else vp.lo
            val yy = y(p)
            paint.color = tickC
            // 死分支（SHOW_AXIS=false）：dp(5.7f) 保持不动；恢复前先定右距（7 档吸 4dp 或 8dp）。
            c.drawText(mkFmt0(p), W - dp(5.7f), yy - dp(1f), paint)
        }
        }
        paint.alpha = 255

        // n 取 vp.ks.size：根数/cw/时间轴/十字/支撑过滤全用它，全函数无第二个列表来源。
        val n = ks.size
        val cw = (plotRight - chartX) / n
        val bw = max(1f, cw * 0.6f)

        // 涨跌实体一律 FILL（用户裁定）；代价是失去空心/实心这重不靠颜色的编码。影线恒 STROKE、同色，勿翻转。
        ks.forEachIndexed { i, k ->
            val cx = chartX + i * cw + cw / 2
            val up = k.c >= k.o
            val col = if (up) upC else dnC
            paint.color = col
            // 线宽 1.5 稿单位（theme.css:686 逐字 stroke-width 1.5）⟹ 1.5 × u，与支撑线同套换算；max(1f,…) 是亚像素下限。
            paint.strokeWidth = max(1f, 1.5f * u)
            paint.style = Paint.Style.STROKE
            c.drawLine(cx, y(k.h), cx, y(k.l), paint)
            val yO = y(k.o)
            val yC = y(k.c)
            val top = min(yO, yC)
            val bodyH = max(1f, abs(yC - yO))
            paint.style = Paint.Style.FILL
            c.drawRect(cx - bw / 2, top, cx + bw / 2, top + bodyH, paint)
        }

        val rows = vp.rv.size
        // 逐档按价格区间求 y（第 i 档 [lo+i*step, lo+(i+1)*step]）；像素等分只在 step==0 的退化区间用。
        val step = if (rows > 0) (vp.hi - vp.lo) / rows else 0.0
        val rh = plotH / rows
        val mx = vp.rv.maxOrNull() ?: 0.0
        val profX = X(0f)
        // 高亮的是支撑命中档（稿 L477，非 POC）；集合与支撑线同源（SupSkip.shownPairs 第二元）。
        val curRef = if (curPx > 0.0) curPx else ks.last().c
        // 勿用除法反推档号：支撑价落在档下沿，((p-lo)/step).toInt() 会取整下沉一档；用 Profile.supIdx。
        // 显示序列只能由 SupSkip.shownPairs 产出，这里只画不判；破位只读「线位 < 现价」，不读 supBreakAt。
        val supShown = SupSkip.shownPairs(vp.sup, vp.supIdx, curRef, skipFirstSup)
        val supShow = supShown.map { it.first }
        val supBins = supShown.map { it.second }.filter { it in 0 until rows }.toSet()
        val supBelowCount = SupSkip.below(vp.sup, curRef).size
        vp.rv.forEachIndexed { i, _ ->
            val yBot = if (step > 0) y(vp.lo + i * step) else m + (rows - i) * rh
            val yTop = if (step > 0) y(vp.lo + (i + 1) * step) else m + (rows - 1 - i) * rh
            val yy = yTop
            // 宽度口径照稿 L1822（底宽 + 按量伸展），稿单位乘 u 落像素。
            val q = vp.rv[i]                                    // 必须是 rv(=ru+rd)，不是 max(ru,rd)
            val w = (if (mx > 0) PROF_BASE + (q / mx * PROF_VAR).toFloat() else 0f) * u
            paint.style = Paint.Style.FILL
            // 稿 L479：命中档 accentFill 满不透明，非高亮档 border-strong @0.55；两者都实心无 alpha。
            paint.color = if (i in supBins) accentFillC else grid
            paint.alpha = 255
            if (i !in supBins) {
                paint.alpha = 140
            }
            val top = yy + 1f
            val bottom = max(top + 1f, yBot - 1f)   // 上下各留 1px 缝（亚像素下限，不是设计值）
            c.drawRect(profX, top, profX + max(if (w > 0) 1f else 0f, w), bottom, paint)
        }
        // 勿改回「分子取 max(ru,rd)」：mx = rv.max() = ru+rd，单边分子会让 q/mx 恒小于 1，柱子顶不满列宽。
        paint.alpha = 255

        // 支撑只画线、无标签片（数值由 mkt_supblock 展示），线只画在 K 线区 [chartX, plotRight]。
        var supCnt = 0
        var supLabelY0 = 0f
        if (supShow.isNotEmpty()) {
            // 只画一条支撑：vp.sup 由高价行扫向低价行（MktData.kt:1611）⟹ supShow[0] 就是屏上那条，勿排序、勿反转。
            val cnt = minOf(1, supShow.size)
            supCnt = cnt
            val ysLine = FloatArray(cnt) { y(supShow[it]) }
            // supLabelY0 只给下面 SHOW_CUR_TAG 死分支的防压逻辑留基准。
            supLabelY0 = ysLine[0]
            for (si in 0 until cnt) {
                val py = ysLine[si]
                // 唯一这条 = 绿（theme.css:702 --up）⟹ 复用蜡烛 upC；勿改回 colorPrimary。
                paint.style = Paint.Style.STROKE
                paint.color = upC
                paint.alpha = 255
                // 线宽 1.5 稿单位（viewBox 380）⟹ 1.5 × W/380；写死 dp(2f) 比稿粗 40%，min 1f 防消失。
                paint.strokeWidth = max(1f, 1.5f * W / 380f)
                c.drawLine(chartX, py, plotRight, py, paint)
            }
        }

        // 现价虚线：稿 L491 stroke=--ink3、width 1、dasharray 3 3 ⟹ 第三档 colorFaint，不是 colorSub。
        val curY = y(curRef)
        val curOnChart = curY >= m && curY <= m + plotH
        if (curOnChart) {
            dashPaint.color = mut
            dashPaint.strokeWidth = max(1f, 1f * u)
            dashPaint.pathEffect = DashPathEffect(floatArrayOf(3f * u, 3f * u), 0f)
            c.drawLine(chartX, curY, plotRight, curY, dashPaint)

            // 现价数值标签按用户裁定删除，图内只留那条虚线；恢复 = SHOW_CUR_TAG 改 true，且先解歧义（改线型，不加字）。
            val SHOW_CUR_TAG = false
            if (SHOW_CUR_TAG) {
                paint.style = Paint.Style.FILL
                paint.textSize = 10f * u
                paint.typeface = interRegular
                paint.textAlign = Paint.Align.RIGHT
                paint.color = mut
                paint.alpha = 255
                val curGap = 5f * u + dp(5.7f)   // 死分支：与 supLabelY0 配对使用
                var tagY = curY
                if (supCnt == 1 && abs(tagY - supLabelY0) < curGap) {
                    tagY = supLabelY0 + if (curY >= supLabelY0) curGap else -curGap
                }
                tagY = max(m, tagY)
                c.drawText("现价 " + MktData.mkFmt(curRef),
                    plotRight - 4f * u, tagY + 3.5f * u, paint)
            }
        }

        // 时间轴按可用宽度算间隔、不够就减档；App 自有元素（稿没有时间轴），墨色沿用 ink3。
        paint.color = mut
        paint.textAlign = Paint.Align.CENTER
        // 必须显式复位 style/strokeWidth/typeface：支撑线留下的 STROKE 会把字描边（「日期字体太粗」只在画了支撑的屏出现）。
        paint.style = Paint.Style.FILL
        paint.strokeWidth = 0f
        paint.typeface = mono
        // 与价格轴刻度同档 11 稿单位；dp(9f) 会与刻度差一档，同屏两套字号。
        paint.textSize = 11f * u
        val tickW = 46f * resources.displayMetrics.density
        val usable = plotRight - chartX
        var ticks = 5
        while (ticks > 2 && usable / (ticks - 1) < tickW) ticks--
        val tickIdx = (0 until ticks).map {
            min(n - 1, ((it.toDouble() * (n - 1)) / (ticks - 1.0)).toInt())
        }
        val mdLabels = tickIdx.map { MktData.fmtMD(ks[it].t) }
        val withDup = mdLabels.size != mdLabels.distinct().size
        // 跨年即强制年月：只按重名换 fmtYM 会漏（月线 5 档跨三年恰好不重名）。
        val spanYear = MktData.fmtYM(ks[tickIdx.first()].t).substringBefore('-') !=
            MktData.fmtYM(ks[tickIdx.last()].t).substringBefore('-')
        for (k in tickIdx.indices) {
            val lbl = if (withDup || spanYear) MktData.fmtYM(ks[tickIdx[k]].t) else mdLabels[k]
            // 6dp 按稿 1:1（viewBox 高 248 − 基线 242）；不在 7 档，已登记 scan_whitelist 的 exceptions。
            c.drawText(lbl, chartX + tickIdx[k] * cw + cw / 2, H - dp(6f), paint)
        }

        val cx0 = crossPx
        val cxi = if (cx0 == null) n - 1
        else max(0, min(n - 1, ((cx0 - chartX - cw / 2) / cw).roundToInt()))
        val info = ks[cxi]
        var legRow = ""
        if (cx0 != null && crossPy != null) {
            val px = chartX + cxi * cw + cw / 2
            val pyy = max(m, min(m + plotH, crossPy!!))
            // 读价用对数反算（线性反算偏高）；档位按价格反算（与剖面同一套 step，不用像素 rh）。
            val pAt = if (useLog) {
                Math.exp(lnLo + (m + plotH - pyy) / plotH * lnSpan)
            } else {
                vp.lo + (m + plotH - pyy) / plotH * (vp.hi - vp.lo)
            }
            val ri = if (step > 0) ((pAt - vp.lo) / step).toInt().coerceIn(0, rows - 1)
            else max(0, min(rows - 1, rows - 1 - ((pyy - m) / rh).toInt()))
            legRow = "行 " + MktData.mkFmt(vp.lo + step * ri) + "~" +
                MktData.mkFmt(vp.lo + step * (ri + 1)) +
                " · 量 " + MktData.mkVol(vp.rv[ri])
            dashPaint.color = mut
            dashPaint.strokeWidth = 1f
            dashPaint.pathEffect = DashPathEffect(floatArrayOf(dp(4f), dp(3f)), 0f)
            c.drawLine(px, m, px, m + plotH, dashPaint)
            c.drawLine(m, pyy, W - m, pyy, dashPaint)
            paint.textSize = dp(10f)
            paint.textAlign = Paint.Align.LEFT
            val pv = pAt
            val label = MktData.mkFmt(pv)
            val tw = paint.measureText(label) + dp(10f)
            paint.color = mut
            val tx = W - m - tw
            // 气泡上移 8dp、高 16dp（7 档吸值）。
            val ty = pyy - dp(8f)
            c.drawRoundRect(RectF(tx, ty, tx + tw, ty + dp(16f)), dp(4f), dp(4f), paint)
            paint.color = attrColor("colorCard")
            c.drawText(label, tx + dp(5f), ty + dp(12f), paint)
        }

        val chg = (info.c - info.o) / info.o * 100
        val ohlc = MktData.fmtDT(info.t) + " 开 " + MktData.mkFmt(info.o) +
            " 高 " + MktData.mkFmt(info.h) + " 低 " + MktData.mkFmt(info.l) +
            " 收 " + MktData.mkFmt(info.c)
        onInfo?.invoke(MktInfo(ohlc, chg >= 0, legRow, vp.poc, vp.vah, vp.val_, n, supShow,
            info.o, info.h, info.l, info.c, info.v, info.t, supBelowCount))
    }

    // 横向几何一律走稿单位；勿引入「看着像几何、其实是审美拍板」的常数。
}
