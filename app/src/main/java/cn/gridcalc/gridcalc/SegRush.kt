package cn.gridcalc.gridcalc

/**
 * 分段吸筹方案计算（纯函数，不落盘、不下单；不含手续费与最小下单量/金额约束）。
 * 数量按交易所精度**向下截断**（不是四舍五入）：金额、名义、保证金、均价一律用截断后的真实数量反推。
 */
/** 分配档：固定 / [LADDER] 递增（越靠低价越重）/ [FADE] 递减（越往低价越轻）/ [RANDOM] 0.5–1.5 倍（可复现）。 */
enum class SegMode(val label: String) {
    FIXED("固定"),
    LADDER("递增"),
    FADE("递减"),
    RANDOM("随机")
}

/** 做多 = 限价买、价格上限→下限；做空 = 限价卖、价格下限→上限（镜像）。共用同一组 [SegMode] 权重档，只换方向口径。 */
enum class SegSide(val label: String) {
    LONG("做多"),
    SHORT("做空")
}

/** 挂单数量精度（小数位）——全 App 唯一一份，全品种统一 3 位（symbol 参数只留给既有调用点，不参与判断）。 */
@Suppress("UNUSED_PARAMETER")
internal fun qtyDecimalsOf(symbol: String): Int = 3

/**
 * 一笔子订单：序号（1 起）、限价、金额、数量。
 * [amount] = qty × price（真实会花掉的钱，不等于分到的那份），垂直加总 = 名义价值总额。
 */
data class SegOrder(val idx: Int, val price: Double, val amount: Double, val qty: Double)

/**
 * 整份分段方案。
 * 【杠杆口径】总投入 = **保证金（本金）**；名义价值 = 总投入 × 杠杆；每笔金额分的是**名义价值**，amountSum = 名义价值总额。
 * 勿改回「总投入 = 名义价值」：那样杠杆只影响爆仓价、不影响能挂多少单。
 * 与网格页口径**故意不同**：网格页数量是用户填的仓位，再乘杠杆等于算两遍；本页无数量输入。
 */
data class SegPlan(
    /** 生成方向；缺省做多（保旧快照/旧调用口径不变）。 */
    val side: SegSide = SegSide.LONG,
    val orders: List<SegOrder>,
    val amountSum: Double,
    val qtySum: Double,
    val margin: Double,
    val leverage: Double,
    val mmr: Double,
    val liqPrice: Double?,
    /** 数量精度（小数位）。表里「数量」列与总数量都按它显示。 */
    val qtyDecimals: Int = 4,
    /** 有多少笔被截断成 0 —— 这些单在交易所根本挂不出去，界面必须报出来。 */
    val zeroQtyCount: Int = 0
) {
    /** 真实成交均价 = 总金额 / 总数量；全部成交时它就是这套分段的成本价。 */
    val avgPrice: Double get() = if (qtySum > 0.0) amountSum / qtySum else 0.0
    val first: SegOrder get() = orders.first()
    val last: SegOrder get() = orders.last()

    /** 爆仓价已高过最低那一笔 = 还没等全部成交就先爆了；屏上那个价按全部成交算，比真实爆仓点晚，必须提醒。 */
    val liqAboveRange: Boolean
        get() = liqPrice != null && if (side == SegSide.LONG) liqPrice >= last.price else liqPrice <= last.price
}

/**
 * 爆仓价越过了哪条风控线（线越高越早被越过）：区间下沿 = 最后几笔没成交就先爆仓；行情支撑线 = 这套吸筹的假设已失效。
 * 任一条被越过都要报，取被越过线里**最高**的那条。行情线只在落在本区间内（≤ 上限）时才计入 —— 别的品种/过期行情的残留值不能拿来染红整页。
 * @return 被判越过的门槛价；没越线或爆仓价未知（杠杆 1 倍）时返回 null。
 */
internal fun liqBreach(
    liq: Double?,
    lowerBound: Double,
    upperBound: Double,
    marketLiqLine: Double?
): Double? {
    if (liq == null || !liq.isFinite()) return null
    val lines = mutableListOf<Double>()
    if (lowerBound.isFinite() && lowerBound > 0.0) lines.add(lowerBound)
    if (marketLiqLine != null && marketLiqLine.isFinite() && marketLiqLine > 0.0 && marketLiqLine <= upperBound) {
        lines.add(marketLiqLine)
    }
    if (lines.isEmpty()) return null
    // 取被越过线里**最高**的那条：它最先被跌破，也最能解释风险。
    return lines.filter { liq >= it }.maxOrNull()
}

/** 越线判据按方向镜像：做多跌破下沿/行情线；做空涨破上沿（行情联动对做空不生效，故只认区间上沿）。 */
internal fun liqBreachBySide(liq: Double?, lowerBound: Double, upperBound: Double, side: SegSide, marketLiqLine: Double?): Double? {
    if (liq == null || !liq.isFinite()) return null
    return if (side == SegSide.LONG) liqBreach(liq, lowerBound, upperBound, marketLiqLine)
    else if (upperBound.isFinite() && upperBound > 0.0 && liq <= upperBound) upperBound else null
}

object SegRush {
    const val MIN_COUNT = 2
    const val MAX_COUNT = 50

    /** 数量精度上下限（小数位）。0 = 只能整数张，8 = 币安最细的一档。 */
    const val MIN_QTY_DECIMALS = 0
    const val MAX_QTY_DECIMALS = 8

    /** 金额精度：分。表里「金额」列、名义总额、均价、保证金都截到这一位（同交易所的显示口径）。 */
    const val MONEY_DECIMALS = 2

    /**
     * 金额向下截到分：先用未截断的数量 × 限价求和，再把结果截到分。
     * 勿改回四舍五入或「逐笔先截再加」：两者都会与交易所确认页差 1 分。
     */
    internal fun truncMoney(raw: Double): Double = truncQty(raw, MONEY_DECIMALS)

    /**
     * 按交易所口径**向下截断**数量。
     * 勿去掉 12 位 HALF_UP 去噪：double 里 0.3 是 0.29999999999999998889，直接截到 2 位会变成 0.29。
     */
    internal fun truncQty(raw: Double, decimals: Int): Double {
        if (!raw.isFinite() || raw <= 0.0) return 0.0
        val dp = decimals.coerceIn(MIN_QTY_DECIMALS, MAX_QTY_DECIMALS)
        val stabilized = java.math.BigDecimal.valueOf(raw)
            .setScale(12, java.math.RoundingMode.HALF_UP)
        return stabilized.setScale(dp, java.math.RoundingMode.DOWN).toDouble()
    }

    /** 杠杆上限 150：全工程只此一处定义、别处不许再写死；Mmr.MMR_KNOWN 末档 150.0 是维持率阶梯端点，不是第二份上限。 */
    const val MAX_LEVERAGE = 150.0

    /**
     * 算一份分段方案；输入不成立时返回 null（由调用方提示，这里不抛异常）。
     * seed 固定 ⟹「随机」档结果可复现，便于对照与回归。
     */
    fun plan(
        upper: Double,
        lower: Double,
        count: Int,
        total: Double,
        mode: SegMode,
        leverage: Double = 1.0,
        seed: Long = 20261123L,
        qtyDecimals: Int = 4,
        byQuantity: Boolean = false,
        side: SegSide = SegSide.LONG
    ): SegPlan? {
        if (!upper.isFinite() || !lower.isFinite() || !total.isFinite()) return null
        if (!leverage.isFinite() || leverage < 1.0 || leverage > MAX_LEVERAGE) return null
        if (upper <= lower || lower <= 0.0 || total <= 0.0) return null
        val n = count.coerceIn(MIN_COUNT, MAX_COUNT)
        val weights = DoubleArray(n) { i ->
            when (mode) {
                SegMode.FIXED -> 1.0
                SegMode.LADDER -> (i + 1).toDouble()          // 越靠下越重
                SegMode.FADE -> (n - i).toDouble()            // 越靠下越轻
                SegMode.RANDOM -> 0.5 + pseudoRand(seed, i)   // 0.5–1.5 倍
            }
        }
        val wsum = weights.sum()
        val span = upper - lower
        // 杠杆放大的是名义价值：保证金由真实占用自动算出。
        val notional = total * leverage
        val dp = qtyDecimals.coerceIn(MIN_QTY_DECIMALS, MAX_QTY_DECIMALS)
        val orders = (0 until n).map { i ->
            // 做多：第 1 笔最贵（上限→下限）；做空：第 1 笔最便宜（下限→上限）。
            val price = if (n == 1) lower else if (side == SegSide.LONG) upper - span * i / (n - 1) else lower + span * i / (n - 1)
            val qty = if (byQuantity) {
                // 币安口径：权重作用在**数量**上（规模 × 权重 ÷ 权重和）再向下截断，金额只是数量的结果。
                truncQty(total * weights[i] / wsum, dp)
            } else {
                // 本页原口径：权重作用在**金额**上，再折成数量并截断
                truncQty(notional * weights[i] / wsum / price, dp)
            }
            // 金额 = **未截断**的 qty × 限价：交易所的名义总额/均价/保证金拿这组原始值求和后再 truncMoney() 到分（逐笔先截再加会差 1 分）。
            SegOrder(i + 1, price, qty * price, qty)
        }
        val amountSum = orders.sumOf { it.amount }
        val qtySum = orders.sumOf { it.qty }
        // 一笔都挂不出去（精度太粗/保证金太小）就不给方案，让界面说清楚
        if (qtySum <= 0.0) return null
        // 保证金按**真实数量**反推：少买了就是少占用，用输入值会高估抗爆能力；界面用 truncMoney() 截到分。
        val margin = amountSum / leverage
        val mmr = mmrOf(leverage)
        val zeroes = orders.count { it.qty <= 0.0 }
        return SegPlan(
            side, orders, amountSum, qtySum, margin, leverage, mmr,
            liqOf(margin, amountSum, qtySum, mmr, side), dp, zeroes
        )
    }

    /**
     * 界面用的输入检查，返回**第一处**说人话的毛病；全对返回 null。
     * 与 plan() 的分工：plan() 对笔数仍然**夹取**（2–50，纯函数），这里是界面关卡，笔数越界**直接报错**而不是悄悄改成合法值 —— 用户填 1 笔却拿到 2 笔，比报错更糟。
     */
    fun check(
        upper: Double,
        lower: Double,
        count: Int,
        total: Double,
        leverage: Double,
        qtyDecimals: Int = 4,
        byQuantity: Boolean = false
    ): String? {
        if (qtyDecimals < MIN_QTY_DECIMALS || qtyDecimals > MAX_QTY_DECIMALS)
            return "数量精度要在 " + MIN_QTY_DECIMALS + "–" + MAX_QTY_DECIMALS + " 位小数（当前 " + qtyDecimals + "）"
        if (!leverage.isFinite() || leverage < 1.0) return "杠杆倍率要 ≥ 1 倍（当前 " + segNum(leverage, 2) + "）"
        if (leverage > MAX_LEVERAGE) return "杠杆倍率最多 " + segNum(MAX_LEVERAGE, 0) + " 倍"
        if (!upper.isFinite() || !lower.isFinite() || upper <= 0.0 || lower <= 0.0) return "区间上下限都要填大于 0 的价格"
        if (upper <= lower) return "区间上限 " + segFixed(upper, 2) + " 要大于下限 " + segFixed(lower, 2)
        if (count < MIN_COUNT || count > MAX_COUNT) return "笔数要在 " + MIN_COUNT + "–" + MAX_COUNT + " 笔（当前 " + count + "）"
        if (!total.isFinite() || total <= 0.0)
            return if (byQuantity) "规模（总数量）要大于 0" else "保证金要大于 0"
        return null
    }

    /**
     * 爆仓价（单向、全仓）：p = (建仓成本 − 保证金) / (持仓 × (1 − MMR))，做空为 (成本 + 保证金) / (持仓 × (1 + MMR))。
     * 三个边界：① 杠杆 = 1 ⟹ 成本 = 本金 ⟹ 解 ≤ 0 ⟹ 返回 **null**（"不会爆仓"），不写 0.00；② MMR ≥ 100% 时爆仓与价格无关，同样返回 null；③ 解 ≤ 0 一律视为"扫不到爆仓点"。
     */
    internal fun liqOf(margin: Double, cost: Double, qty: Double, mmr: Double, side: SegSide = SegSide.LONG): Double? {
        if (!margin.isFinite() || !cost.isFinite() || !qty.isFinite()) return null
        if (qty <= 0.0 || mmr >= 1.0) return null
        // 做多 p = (cost−margin)/(qty×(1−mmr))；做空 p = (cost+margin)/(qty×(1+mmr))
        val denom = qty * if (side == SegSide.LONG) (1.0 - mmr) else (1.0 + mmr)
        val numerator = if (side == SegSide.LONG) cost - margin else cost + margin
        val p = numerator / denom
        return if (p.isFinite() && p > 0.0) p else null
    }

    /** xorshift 混一个稳定的 [0,1) 伪随机数；不用 java.util.Random 是为了跨 JDK/平台可复现。 */
    private fun pseudoRand(seed: Long, i: Int): Double {
        var x = seed * 6364136223846793005L + (i + 1) * 1442695040888963407L
        x = x xor (x ushr 33)
        x *= -49064778989728563L
        x = x xor (x ushr 29)
        val u = (x ushr 11).toDouble() / (1L shl 53).toDouble()
        return if (u.isFinite()) u.coerceIn(0.0, 1.0) else 0.5
    }
}

/** 金额专用：无千分位逗号 + **固定两位**（数字里不出现千分位逗号）。 */
internal fun segMoney(v: Double): String {
    if (!v.isFinite()) return "—"
    val df = java.text.DecimalFormat(
        "0.00",
        java.text.DecimalFormatSymbols(java.util.Locale.US)
    )
    return df.format(v)
}

/**
 * 无千分位逗号 + **固定 dp 位小数**（尾零补齐），表格列专用。
 * 勿改用 segNum：它吃掉尾零，同一列里位数不齐、右对齐参差。
 */
internal fun segFixed(v: Double, dp: Int): String {
    if (!v.isFinite()) return "—"
    val n = dp.coerceIn(0, 8)
    val pattern = if (n == 0) "0" else "0." + "0".repeat(n)
    val df = java.text.DecimalFormat(
        pattern,
        java.text.DecimalFormatSymbols(java.util.Locale.US)
    )
    return df.format(v)
}

/** 无千分位逗号 + 最多 maxDp 位小数（尾零由 pattern 的 # 吃掉），用于界面上的价格/金额/数量。 */
internal fun segNum(v: Double, maxDp: Int): String {
    if (!v.isFinite()) return "—"
    val dp = maxDp.coerceIn(0, 8)
    val pattern = if (dp == 0) "0" else "0." + "#".repeat(dp)
    val df = java.text.DecimalFormat(
        pattern,
        java.text.DecimalFormatSymbols(java.util.Locale.US)
    )
    return df.format(v)
}
