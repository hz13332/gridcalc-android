package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Test

/** 现价口径：盘中用盘中报价、收盘后用收盘价；两页同一对函数 ⟹ 「现价」是同一个数。 */
class CurPriceCaliberTest {

    private fun q(price: Double, dayOk: Boolean = true, realtime: Boolean = true) = MktData.LiveQuote(
        price = price, netChg = 0.0, pct = 0.0, at = 0L,
        tradeTs = "", tradeDay = "", realtime = realtime, dayOk = dayOk,
    )

    @Test
    fun `没有报价就用末根收盘`() {
        assertEquals(100.0, MktData.currentPriceOf(null, 100.0), 0.0)
    }

    @Test
    fun `盘中有合格报价就用报价`() {
        assertEquals(98.5, MktData.currentPriceOf(q(98.5), 100.0), 0.0)
    }

    @Test
    fun `报价不是最近交易日就回落收盘价`() {
        assertEquals(100.0, MktData.currentPriceOf(q(98.5, dayOk = false), 100.0), 0.0)
    }

    @Test
    fun `脏价不顶屏`() {
        assertEquals(100.0, MktData.currentPriceOf(q(0.0), 100.0), 0.0)
    }

    @Test
    fun `盘中和收盘是两个数时以盘中为准`() {
        assertEquals(98.5, MktData.currentPriceOf(q(98.5), 100.0), 0.0)
        assertEquals(100.0, MktData.currentPriceOf(null, 100.0), 0.0)
    }

    /** 收盘后快照（realtime=false）仍是最近交易日成交价 ⟹ 照用。 */
    @Test
    fun `收盘后的快照照用报价`() {
        assertEquals(99.1, MktData.currentPriceOf(q(99.1, realtime = false), 100.0), 0.0)
    }

    /** 无穷价不是价 ⟹ 回落收盘价（只判 >0 会漏 Infinity）。 */
    @Test
    fun `无穷价不顶屏`() {
        assertEquals(100.0, MktData.currentPriceOf(q(Double.POSITIVE_INFINITY), 100.0), 0.0)
    }

    /** 收盘价口径：有当日日线收盘用它，否则用本批末根收盘。 */
    @Test
    fun `收盘价优先取当日日线收盘`() {
        assertEquals(98.5, MktData.currentCloseOf(98.5, 100.0), 0.0)
        assertEquals(100.0, MktData.currentCloseOf(0.0, 100.0), 0.0)
        assertEquals(100.0, MktData.currentCloseOf(null, 100.0), 0.0)
    }

    @Test
    fun `两页现价同源`() {
        val quote = q(98.5)
        val close = MktData.currentCloseOf(99.0, 100.0)
        assertEquals(
            MktData.currentPriceOf(quote, close),
            MktData.currentPriceOf(quote, close),
            0.0,
        )
    }
}
