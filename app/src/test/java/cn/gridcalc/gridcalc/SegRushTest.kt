package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 分段吸筹纯算法。断言只覆盖「用户可以眼见的性质」，不复制实现细节。 */
class SegRushTest {

    @Test
    fun fixedModeSplitsTotalEqually() {
        // 每笔金额都往下让掉零头：断言「差在零头之内」＋「总额只少不多」，不是精确相等。
        val p = SegRush.plan(upper = 100.0, lower = 80.0, count = 5, total = 1000.0, mode = SegMode.FIXED)!!
        assertEquals(5, p.orders.size)
        p.orders.forEach { assertEquals("固定档：每笔金额应贴着 200", 200.0, it.amount, 0.01) }
        assertTrue("截断只会少花，不会超花", p.amountSum <= 1000.0)
        assertEquals(1000.0, p.amountSum, 0.1)
    }

    @Test
    fun ladderGrowsWithDepthAndFadeShrinks() {
        val ladder = SegRush.plan(100.0, 80.0, 5, 1500.0, SegMode.LADDER)!!
        for (i in 1 until ladder.orders.size) {
            assertTrue("递增档：越靠下金额越大", ladder.orders[i].amount > ladder.orders[i - 1].amount)
        }
        val fade = SegRush.plan(100.0, 80.0, 5, 1500.0, SegMode.FADE)!!
        for (i in 1 until fade.orders.size) {
            assertTrue("递减档：越靠下金额越小", fade.orders[i].amount < fade.orders[i - 1].amount)
        }
        assertEquals(1500.0, ladder.amountSum, 0.1)
        assertEquals(1500.0, fade.amountSum, 0.1)
    }

    @Test
    fun pricesRunFromUpperToLower() {
        val p = SegRush.plan(upper = 352.11, lower = 272.85, count = 4, total = 800.0, mode = SegMode.FIXED)!!
        assertEquals(352.11, p.orders.first().price, 1e-9)
        assertEquals(272.85, p.orders.last().price, 1e-9)
        for (i in 1 until p.orders.size) {
            assertTrue("价格必须单调向下", p.orders[i].price < p.orders[i - 1].price)
        }
    }

    @Test
    fun randomModeIsReproducibleAndBanded() {
        val a = SegRush.plan(100.0, 50.0, 8, 900.0, SegMode.RANDOM)!!
        val b = SegRush.plan(100.0, 50.0, 8, 900.0, SegMode.RANDOM)!!
        assertEquals(a.amountSum, b.amountSum, 1e-9)
        val flat = 900.0 / 8
        a.orders.forEach {
            assertTrue("随机档单笔金额应落在均值附近", it.amount in (flat * 0.4)..(flat * 1.6))
        }
        assertEquals(900.0, a.amountSum, 0.1)
    }

    @Test
    fun rejectsInvertedOrEmptyInput() {
        assertNull(SegRush.plan(80.0, 100.0, 5, 500.0, SegMode.FIXED))
        assertNull(SegRush.plan(100.0, 100.0, 5, 500.0, SegMode.FIXED))
        assertNull(SegRush.plan(100.0, 80.0, 5, 0.0, SegMode.FIXED))
        assertNull(SegRush.plan(100.0, -1.0, 5, 500.0, SegMode.FIXED))
    }

    @Test
    fun totalQtyMatchesTheRoundedColumnToDisplayPrecision() {
        // 数量现在**本身就截断到精度**了，所以统计条的总数量与逐行相加必须分毫不差。
        val p = SegRush.plan(352.11, 272.85, 5, 1000.0, mode = SegMode.LADDER, leverage = 10.0)!!
        val columnSum = p.orders.sumOf { Math.round(it.qty * 10000.0) / 10000.0 }
        assertEquals(p.qtySum, columnSum, 1e-9)
        assertEquals(33.6344, p.qtySum, 1e-4)
    }

    @Test
    fun quantityIsTruncatedDownNotRoundedToNearest() {
        // 币安口径：数量只舍不入（5.5555→5.5）；金额 = 真实数量 × 限价（5.5×90=495）；保证金按真实占用反推。
        val p = SegRush.plan(upper = 100.0, lower = 90.0, count = 2, total = 1000.0,
            mode = SegMode.FIXED, leverage = 1.0, qtyDecimals = 1)!!
        assertEquals(5.0, p.orders[0].qty, 1e-9)          // 500 / 100
        assertEquals(5.5, p.orders[1].qty, 1e-9)          // 500 / 90 = 5.5555 → 5.5
        assertEquals(10.5, p.qtySum, 1e-9)
        assertEquals(995.0, p.amountSum, 1e-6)
        assertEquals(495.0, p.orders[1].amount, 1e-6)
        assertEquals(995.0, p.margin, 1e-6)
    }

    @Test
    fun truncationSurvivesFloatingPointNoise() {
        // 0.3 在 double 里是 0.29999999999999998889，直接 setScale(DOWN) 变 0.29 —— 这条钉住 12 位去噪。
        assertEquals(0.3, SegRush.truncQty(0.3, 2), 1e-12)
        assertEquals(2.1052, SegRush.truncQty(200.0 / 95.0, 4), 1e-12)
        assertEquals(0.0, SegRush.truncQty(0.004, 2), 1e-12)
    }

    @Test
    fun truncationLossMatchesTheExchangeStory() {
        // 逐笔截断「只少不多」，损失比例应在同一量级（笔数 × 半步长）；这页输入是保证金不是规模，总量不会正好相等。
        val p = SegRush.plan(717.0, 531.0, 13, 1221.58, mode = SegMode.FADE,
            leverage = 2.0, qtyDecimals = 2)!!
        p.orders.forEach { o ->
            val twoDp = Math.round(o.qty * 100.0) / 100.0
            assertEquals("数量必须已经落在 2 位小数上", twoDp, o.qty, 1e-9)
            assertEquals("金额 = 真实数量 × 限价", o.qty * o.price, o.amount, 1e-6)
        }
        assertEquals(0, p.zeroQtyCount)
        val untruncated = 1221.58 * 2.0
        assertEquals(3.69, p.qtySum, 0.02)          // 未截断时应约 3.73
        assertEquals(untruncated, p.amountSum, untruncated * 0.02)
    }

    @Test
    fun quantityBasisReproducesTheExchangeSheetHeavyAtTheBottom() {
        // 币安确认页（SKHYNIX/USDT 永续，规模 3.73、13 笔、531→717、2 倍，最低价那笔最大）：按数量加权 + 逐笔截断必须逐格复现 3.67 / 名义 2,174.91 / 均价 592.61 / 保证金 1,087.45。
        val p = SegRush.plan(717.0, 531.0, 13, 3.73, SegMode.LADDER,
            leverage = 2.0, qtyDecimals = 2, byQuantity = true)!!
        assertEquals(0.53, p.orders.last().qty, 1e-9)
        assertEquals(0.04, p.orders.first().qty, 1e-9)
        assertEquals(3.67, p.qtySum, 1e-9)
        assertEquals(2174.91, SegRush.truncMoney(p.amountSum), 1e-9)
        assertEquals(592.61, SegRush.truncMoney(p.avgPrice), 1e-9)
        assertEquals(1087.45, SegRush.truncMoney(p.margin), 1e-9)
    }

    @Test
    fun quantityBasisReproducesTheExchangeSheetHeavyAtTheTop() {
        val p = SegRush.plan(717.0, 531.0, 13, 3.73, SegMode.FADE,
            leverage = 2.0, qtyDecimals = 2, byQuantity = true)!!
        assertEquals(0.53, p.orders.first().qty, 1e-9)
        assertEquals(0.04, p.orders.last().qty, 1e-9)
        assertEquals(3.67, p.qtySum, 1e-9)
        assertEquals(2405.24, SegRush.truncMoney(p.amountSum), 1e-9)
        assertEquals(655.38, SegRush.truncMoney(p.avgPrice), 1e-9)
        assertEquals(1202.62, SegRush.truncMoney(p.margin), 1e-9)
    }

    @Test
    fun moneyBasisAndQuantityBasisAreDeliberatelyDifferent() {
        // 按金额分与按数量分总量不同（3.69 vs 3.67）—— 钉住差异，勿「顺手统一」。
        val money = SegRush.plan(717.0, 531.0, 13, 1221.58, SegMode.FADE,
            leverage = 2.0, qtyDecimals = 2)!!
        val qty = SegRush.plan(717.0, 531.0, 13, 3.73, SegMode.FADE,
            leverage = 2.0, qtyDecimals = 2, byQuantity = true)!!
        assertTrue(money.qtySum > qty.qtySum)
        assertEquals(3.69, money.qtySum, 0.02)
        assertEquals(3.67, qty.qtySum, 1e-9)
    }

    @Test
    fun quantityBasisNamesTheScaleFieldWhenEmpty() {
        assertTrue(SegRush.check(717.0, 531.0, 13, 0.0, 2.0, 2, true)!!.contains("规模"))
        assertTrue(SegRush.check(717.0, 531.0, 13, 0.0, 2.0, 2, false)!!.contains("保证金"))
    }

    @Test
    fun coarsePrecisionNeverSilentlyDropsEverything() {
        // BTC 那种价位用 0 位小数：每笔都会被截成 0。不能给一份"全是 0"的方案
        assertNull(SegRush.plan(upper = 102000.0, lower = 98000.0, count = 5, total = 1000.0,
            mode = SegMode.FIXED, leverage = 10.0, qtyDecimals = 0))
        val p = SegRush.plan(102000.0, 98000.0, 5, 1000.0, SegMode.FIXED, 10.0, qtyDecimals = 4)!!
        assertTrue(p.qtySum > 0.0)
        assertEquals(0, p.zeroQtyCount)
    }

    @Test
    fun checkAcceptsSaneInput() {
        assertNull(SegRush.check(352.11, 272.85, 5, 1000.0, 10.0))
    }

    @Test
    fun checkNamesTheOffendingField() {
        assertEquals("区间上限 531.00 要大于下限 717.00", SegRush.check(531.0, 717.0, 13, 2000.0, 45.0))
        assertTrue(SegRush.check(352.11, 272.85, 1, 1000.0, 10.0)!!.contains("笔数"))
        assertTrue(SegRush.check(352.11, 272.85, 5, 0.0, 10.0)!!.contains("保证金"))
        assertTrue(SegRush.check(352.11, 272.85, 5, 1000.0, 0.5)!!.contains("杠杆"))
        assertTrue(SegRush.check(352.11, 272.85, 5, 1000.0, 200.0)!!.contains("杠杆"))
    }

    @Test
    fun leverageScalesNotionalNotMargin() {
        val p = SegRush.plan(300.0, 200.0, 5, 1000.0, SegMode.FIXED, leverage = 10.0)!!
        // 口径：输入保证金（本金），杠杆放大名义；margin 按**真实占用**反推，所以是 1000 附近而不是恰好 1000。
        assertEquals(1000.0, p.margin, 0.05)
        assertEquals(10_000.0, p.amountSum, 0.5)
        val base = SegRush.plan(300.0, 200.0, 5, 1000.0, SegMode.FIXED, leverage = 1.0)!!
        assertEquals(base.avgPrice, p.avgPrice, 0.1)
    }

    @Test
    fun liquidationPriceSitsExactlyOnMaintenanceRequirement() {
        val p = SegRush.plan(300.0, 200.0, 5, 1000.0, SegMode.LADDER, leverage = 10.0)!!
        val liq = p.liqPrice!!
        // 定义式钉死：权益(liq) == MMR × 持仓 × liq。公式改错这里必红。
        val equity = p.margin + p.qtySum * liq - p.amountSum
        assertEquals(p.mmr * p.qtySum * liq, equity, 1e-6)
        assertEquals(0.05, p.mmr, 1e-12)   // 10x ⟹ 5% 档
    }

    @Test
    fun oneXNeverLiquidates() {
        val p = SegRush.plan(300.0, 200.0, 5, 1000.0, SegMode.FIXED, leverage = 1.0)!!
        // 成本恰好等于本金 ⟹ 解 ≤ 0 ⟹ null（「不爆仓」），不是 0.00
        assertNull(p.liqPrice)
        assertFalse(p.liqAboveRange)
    }

    @Test
    fun rejectsLeverageOutsideSupportedRange() {
        assertNull(SegRush.plan(300.0, 200.0, 5, 1000.0, SegMode.FIXED, leverage = 0.5))
        assertNull(SegRush.plan(300.0, 200.0, 5, 1000.0, SegMode.FIXED, leverage = 151.0))
    }

    @Test
    fun fixedDecimalsPadTrailingZerosForTableColumns() {
        assertEquals("332.30", segFixed(332.295, 2))
        assertEquals("0.6400", segFixed(0.64, 4))
        assertEquals("1142.47", segFixed(1142.4712, 2))
        assertEquals("—", segFixed(Double.NaN, 2))
    }

    @Test
    fun clampsCountIntoSupportedRange() {
        val p = SegRush.plan(100.0, 80.0, 1, 300.0, SegMode.FIXED)!!
        assertEquals(SegRush.MIN_COUNT, p.orders.size)
        val q = SegRush.plan(100.0, 80.0, 999, 300.0, SegMode.FIXED)!!
        assertEquals(SegRush.MAX_COUNT, q.orders.size)
    }

    // ─── 爆仓价 vs 风控线 ───

    @Test
    fun liqBreachKeepsTheOldLowerBoundRule() {
        // 283.20 站在区间下沿 272.85 之上 ⟹ 越线，门槛就是下沿
        assertEquals(272.85, liqBreach(283.20, 272.85, 352.11, null)!!, 1e-9)
        assertNull(liqBreach(260.00, 272.85, 352.11, null))
    }

    @Test
    fun liqBreachRedsOnTheSecondSupportEvenBelowTheRangeFloor() {
        // 爆仓价 300 还在下沿 272.85 之上，更已高过行情线 295 ⟹ 必须报
        assertEquals(295.00, liqBreach(300.00, 272.85, 352.11, 295.00)!!, 1e-9)
    }

    @Test
    fun liqBreachTakesTheHigherOfTheTwoLines() {
        assertEquals(295.00, liqBreach(310.00, 272.85, 352.11, 295.00)!!, 1e-9)
        assertEquals(272.85, liqBreach(283.20, 272.85, 352.11, 200.00)!!, 1e-9)
    }

    @Test
    fun liqBreachIgnoresSupportOutsideTheRange() {
        // 行情线 900 落在区间上限之上（别的品种的残留值）⟹ 不计入，仍只按下沿判：283.20 越线
        assertEquals(272.85, liqBreach(283.20, 272.85, 352.11, 900.00)!!, 1e-9)
        // 同一条线落在区间内（350）但爆仓价 283.20 在它下方 ⟹ 支撑没被跌破，仍只因下沿报，报下沿
        assertEquals(272.85, liqBreach(283.20, 272.85, 352.11, 350.00)!!, 1e-9)
        // 爆仓价站上 350 ⟹ 两条都被越过，报更高的 350（行情线）
        assertEquals(350.00, liqBreach(360.00, 272.85, 352.11, 350.00)!!, 1e-9)
    }

    @Test
    fun liqBreachIsSilentWithoutALiqPrice() {
        assertNull(liqBreach(null, 272.85, 352.11, 295.00))
    }

    // ─── 做空 ───

    @Test
    fun shortRunsPricesFromLowerToUpper() {
        val p = SegRush.plan(300.0, 200.0, 5, 1000.0, SegMode.LADDER, leverage = 10.0, side = SegSide.SHORT)!!
        assertEquals(SegSide.SHORT, p.side)
        assertEquals(200.0, p.orders.first().price, 1e-9)
        assertEquals(300.0, p.orders.last().price, 1e-9)
        // 镜像做多的「越跌越重」⟹ 做空「越涨越重」：最后一笔（最高价）数量最大
        assertEquals(p.orders.maxOf { it.qty }, p.orders.last().qty, 1e-9)
    }

    @Test
    fun shortLiquidationSitsAboveAverageAndBreachesUpper() {
        val p = SegRush.plan(300.0, 200.0, 5, 1000.0, SegMode.LADDER, leverage = 10.0, side = SegSide.SHORT)!!
        val liq = p.liqPrice!!
        assertTrue(liq > p.avgPrice)
        // 做空镜像定义式：权益(p) = margin + cost − qty×p = mmr × qty × p
        assertEquals(p.mmr * p.qtySum * liq, p.margin + p.amountSum - p.qtySum * liq, 1e-6)
        assertEquals(300.0, liqBreachBySide(liq, 200.0, 300.0, SegSide.SHORT, null)!!, 1e-9)
        // 上沿压到爆仓价之下（价格还没走到原上沿就已强平）⟹ 不越线
        assertNull(liqBreachBySide(liq, 100.0, liq - 1.0, SegSide.SHORT, null))
        // 行情联动对做空不生效：即使传入行情线也不改变判据
        assertEquals(300.0, liqBreachBySide(liq, 200.0, 300.0, SegSide.SHORT, 250.0)!!, 1e-9)
    }

    @Test
    fun longKeepsOldNumbersAfterSideWasAdded() {
        val old = SegRush.plan(300.0, 200.0, 5, 1000.0, SegMode.LADDER, leverage = 10.0)!!
        assertEquals(SegSide.LONG, old.side)
        assertEquals(300.0, old.orders.first().price, 1e-9)
        assertTrue(old.liqPrice!! < old.avgPrice)
    }

    @Test
    fun allSymbolsUseThreeDecimalsAndGoldFixesTheReportedAverageAndMargin() {
        // 币安确认页（XAUUSD 3640→2091、20 笔、1.39、3 倍）：1.380 / 名义 3595.42 / 均价 2605.37；2 位则给 1.27 / 3276.80 / 2580.15 ⟹ 全品种统一 3 位。
        assertEquals(3, qtyDecimalsOf("SKHYNIX"))
        assertEquals(3, qtyDecimalsOf("XAUUSD"))
        assertEquals(3, qtyDecimalsOf(" xauusdt "))
        val gold = SegRush.plan(3640.0, 2091.0, 20, 1.39, SegMode.LADDER,
            leverage = 3.0, qtyDecimals = qtyDecimalsOf("XAUUSD"), byQuantity = true)!!
        assertEquals(0, gold.zeroQtyCount)
        assertEquals(1.38, gold.qtySum, 1e-9)
        assertEquals(3595.42, SegRush.truncMoney(gold.amountSum), 1e-9)
        assertEquals(2605.38, SegRush.truncMoney(gold.avgPrice), 1e-9)
        assertEquals(1198.47, SegRush.truncMoney(gold.margin), 1e-9)
        val wrong = SegRush.plan(3640.0, 2091.0, 20, 1.39, SegMode.LADDER,
            leverage = 3.0, qtyDecimals = 2, byQuantity = true)!!
        assertEquals(2580.15, SegRush.truncMoney(wrong.avgPrice), 1e-9)
    }
}
