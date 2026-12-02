package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * 美股「报价 vs 历史批次」日期一致性：报价日早于批次日即拒收，否则会出现「价格/标签更新、K 线不更新」。
 * olderThanBatch 只判「报价日 < 批次日」；无 LastDaily 时回退旧行为（不拒收）。
 */
class LiveQuoteBatchTest {

    private fun utcDay(s: String): Long =
        SimpleDateFormat("MM/dd/yyyy", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }.parse(s)!!.time

    private fun quote(tradeTs: String, tradeDay: String): MktData.LiveQuote =
        MktData.LiveQuote(
            price = 200.13, netChg = -6.56, pct = -3.17,
            at = System.currentTimeMillis(),
            tradeTs = tradeTs, tradeDay = tradeDay,
            realtime = false, dayOk = true
        )

    @Test
    fun tradeDateMsParsesEtTradeDay() {
        val q = quote("Nov 4, 2026 4:00 PM ET", "11/04")
        assertTrue("应解析出成交日", q.tradeDateMs() > 0L)
        // 美东 11/04 00:00 = 11/04 04:00Z，必须早于 11/05 的 UTC 批次日。
        assertTrue(q.tradeDateMs() < utcDay("11/05/2026"))
    }

    @Test
    fun oldQuoteIsOlderThanNewBatch() {
        val batch = utcDay("11/05/2026")
        assertTrue(quote("Nov 4, 2026 4:00 PM ET", "11/04").olderThanBatch(batch))
    }

    @Test
    fun sameDayQuoteIsNotOlder() {
        val batch = utcDay("11/05/2026")
        assertTrue(!quote("Nov 5, 2026 9:31 AM ET", "11/05").olderThanBatch(batch))
        assertTrue(!quote("Nov 6, 2026 9:31 AM ET", "11/06").olderThanBatch(batch))
    }

    @Test
    fun unparseableQuoteDateFallsBackToLegacy() {
        val q = quote("", "")
        assertEquals(0L, q.tradeDateMs())
        assertTrue("无法解析日期时不得拒收", !q.olderThanBatch(utcDay("11/05/2026")))
    }

    @Test
    fun liveQuoteForBatchRejectsOldAcceptsNew() {
        val sym = "ZZTEST_BATCH"
        MktData.putLastDaily(sym, utcDay("11/05/2026"), 181.60, 200.13)
        val old = quote("Nov 4, 2026 4:00 PM ET", "11/04")
        val same = quote("Nov 5, 2026 9:31 AM ET", "11/05")
        assertNull("旧报价必须被拒（改用 LastDaily 收盘）", MktData.liveQuoteForBatch(sym, old))
        assertNotNull("同批次日报价应接受", MktData.liveQuoteForBatch(sym, same))
        assertNull("null 报价仍为 null", MktData.liveQuoteForBatch(sym, null))
    }

    @Test
    fun withoutLastDailyKeepsLegacyAccept() {
        // 没有历史日线时保持旧行为：不因日期拒收。
        val sym = "ZZTEST_NO_BATCH"
        assertNull(MktData.lastDailyOf(sym))
        val old = quote("Nov 4, 2026 4:00 PM ET", "11/04")
        assertNotNull(MktData.liveQuoteForBatch(sym, old))
    }

    @Test
    fun lastDailyExposesCloseAndPrevClose() {
        val sym = "ZZTEST_LAST_DAILY"
        val t = utcDay("11/05/2026")
        MktData.putLastDaily(sym, t, 181.60, 200.13, 12345L)
        val d = MktData.lastDailyOf(sym)
        assertNotNull(d)
        assertEquals(t, d!!.t)
        assertEquals(181.60, d.close, 1e-9)
        assertEquals(200.13, d.prevClose, 1e-9)
        assertEquals("日线批次取数时刻", 12345L, d.at)
        assertEquals(-18.53, d.close - d.prevClose, 1e-9)
        assertEquals(-9.26, (d.close - d.prevClose) / d.prevClose * 100.0, 0.01)
    }

    @Test
    fun cacheOlderThanDailyRule() {
        // 缓存命中后的唯一刷新判据：日线批次比缓存新才补一次，否则零 K 线请求。
        assertTrue("日线批次更新 → 需要刷新", MktData.cacheOlderThanDaily(200L, 100L))
        assertTrue(!MktData.cacheOlderThanDaily(100L, 100L))
        assertTrue(!MktData.cacheOlderThanDaily(100L, 200L))
        assertTrue("缓存时刻未知不刷", !MktData.cacheOlderThanDaily(200L, 0L))
        assertTrue("无日线批次不刷", !MktData.cacheOlderThanDaily(0L, 100L))
    }

    @Test
    fun lastDailyRejectsInvalidRows() {
        val sym = "ZZTEST_INVALID"
        MktData.putLastDaily(sym, 0L, 181.60, 200.13)
        MktData.putLastDaily(sym, utcDay("11/05/2026"), 0.0, 200.13)
        assertNull("t<=0 或 close<=0 不得写入", MktData.lastDailyOf(sym))
    }
}
