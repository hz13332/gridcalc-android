package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * [MktData.quoteForPrice] 是「报价能否顶替本批末根收盘」的唯一判据：dayOk ∧ 报价日 ≥ 本批日 ∧ price > 0。
 * 任一不满足 ⟹ 回落本批末根收盘（旧行为）。纯 JVM，不碰网络。
 */
class QuoteForPriceTest {

    private fun utcDay(s: String): Long =
        SimpleDateFormat("MM/dd/yyyy", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }.parse(s)!!.time

    private fun q(
        price: Double = 200.13,
        dayOk: Boolean = true,
        tradeTs: String = "Nov 26, 2026 11:14 AM ET"
    ) = MktData.LiveQuote(
        price = price, netChg = 1.0, pct = 0.5,
        at = System.currentTimeMillis(), tradeTs = tradeTs, tradeDay = "11/26",
        realtime = true, dayOk = dayOk
    )

    @Test
    fun acceptsQuoteOfLatestTradingDay() {
        assertEquals(200.13, MktData.quoteForPrice(q(), 0L)?.price ?: 0.0, 1e-9)
    }

    @Test
    fun rejectsQuoteWithoutRecentTradingDay() {
        assertNull(MktData.quoteForPrice(q(dayOk = false), 0L))
    }

    @Test
    fun rejectsQuoteOlderThanBatch() {
        val batchT = utcDay("11/26/2026")
        val old = q(tradeTs = "Nov 25, 2026 4:00 PM ET")
        assertNull(MktData.quoteForPrice(old, batchT))
    }

    @Test
    fun rejectsNonPositivePrice() {
        assertNull(MktData.quoteForPrice(q(price = 0.0), 0L))
    }

    @Test
    fun noQuoteFallsBackToBatchClose() {
        assertNull(MktData.quoteForPrice(null, 0L))
    }

    // 内存与落盘共用同一条「新盖旧」判据。
    @Test fun shouldReplaceAcceptsNewer() {
        assertTrue(MktData.shouldReplace(1_000L, 2_000L))
    }

    @Test fun shouldReplaceAcceptsSameInstant() {
        assertTrue(MktData.shouldReplace(2_000L, 2_000L))
    }

    @Test fun shouldReplaceRejectsOlder() {
        assertFalse(MktData.shouldReplace(2_000L, 1_000L))
    }

    @Test fun shouldReplaceAcceptsFirstEverQuote() {
        assertTrue(MktData.shouldReplace(0L, 1L))
    }

    // 锚点 = max(LastDaily, 本批末根)：冷启动也有闸。
    @Test fun anchorFallsBackToBatchLastBarWithoutLastDaily() {
        // 必须用独立品种：LAST_DAILY 是进程内单例，共用名字会按方法执行顺序随机失败。
        assertEquals(7_000L, MktData.batchAnchor("ZZANCHOR0", 7_000L))
    }

    @Test fun anchorPrefersDailyOverOlderLastBar() {
        MktData.putLastDaily("ZZANCHOR", 9_000L, 10.0, 9.0)
        assertEquals(9_000L, MktData.batchAnchor("ZZANCHOR", 7_000L))
        assertEquals(9_000L, MktData.batchAnchor("ZZANCHOR", 9_000L))
    }

    @Test fun anchorPrefersNewerLastBarOverDaily() {
        MktData.putLastDaily("ZZANCHOR2", 9_000L, 10.0, 9.0)
        assertEquals(12_000L, MktData.batchAnchor("ZZANCHOR2", 12_000L))
    }
}
