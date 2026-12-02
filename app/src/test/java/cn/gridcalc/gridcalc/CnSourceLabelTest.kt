package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Test

/** A/H 源名行：数据日期 + 收盘/盘中（交易时段内改用取数时刻，与韩股同口径）。 */
class CnSourceLabelTest {
    private fun at(iso: String): Long = java.time.Instant.parse(iso).toEpochMilli()

    // 11:00 GMT+8 = 港股/A 股盘中
    private val now = at("2026-12-02T03:00:00Z")

    @Test
    fun liveSessionUsesFetchAge() {
        val t = at("2026-12-02T00:00:00Z")   // 末根日线就是今天（盘中桶）
        assertEquals("Tencent · 2 分钟前", MktData.cnSourceLabel(t, now, "开盘", "2 分钟前"))
    }

    @Test
    fun sameDayButNotTradingShowsDate() {
        val t = at("2026-12-02T00:00:00Z")
        assertEquals("Tencent · 12/02 盘中", MktData.cnSourceLabel(t, now, "午休", "2 分钟前"))
        assertEquals("Tencent · 12/02 盘中", MktData.cnSourceLabel(t, now, "收盘", "2 分钟前"))
    }

    @Test
    fun previousDayIsClose() {
        val t = at("2026-12-01T00:00:00Z")
        assertEquals("Tencent · 12/01 收盘", MktData.cnSourceLabel(t, now, "开盘", "2 分钟前"))
    }

    @Test
    fun unknownDateFallsBackToKline() {
        assertEquals("Tencent · K线", MktData.cnSourceLabel(0L, now, "开盘", "2 分钟前"))
    }
}
