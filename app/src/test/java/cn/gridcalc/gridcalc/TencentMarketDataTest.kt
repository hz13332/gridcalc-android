package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TencentMarketDataTest {
    @Test
    fun classifiesAndNormalizesAshareAndHKCodes() {
        assertEquals("ashare", MktData.symType("sh688825"))
        assertEquals("hk", MktData.symType("00700"))
        assertEquals("hk", MktData.symType("HK00700"))
        assertEquals("kr", MktData.symType("000660"))
        assertEquals("sh688825", MktData.tencentSymbol("SH688825"))
        assertEquals("hk00700", MktData.tencentSymbol("00700"))
        assertEquals("hk00001", MktData.tencentSymbol("HK1"))
        assertNull(MktData.tencentSymbol("AAPL"))
        assertEquals("CNY", MktData.FX.curOf("SH688825"))
        assertEquals("HKD", MktData.FX.curOf("00700"))
        assertEquals("KRW", MktData.FX.curOf("000660"))
        assertEquals("USD", MktData.FX.curOf("AAPL"))
    }

    @Test
    fun AandHKSymbolsHaveExactlyOneTencentLeg() {
        assertEquals(listOf("Tencent"), MktData.legNames("SH688825"))
        assertEquals(listOf("Tencent"), MktData.legNames("00700"))
        assertEquals(listOf("Nasdaq"), MktData.legNames("AAPL"))
        assertEquals(listOf("Naver"), MktData.legNames("000660"))
    }

    @Test
    fun parsesAdjustedTencentRowsAndSortsByDate() {
        val payload = """
            {"data":{"sh688825":{"qfqday":[
              ["2026-11-18","10.0","10.5","11.0","9.5","100","1050"],
              ["2026-11-16","8.0","9.0","10.0","7.0","90","810"],
              ["2026-11-17","9.0","10.0","10.5","8.5","95","950"]
            ]}}}
        """.trimIndent()
        val bars = MktData.parseTencentKlines(payload, "sh688825", "D").single().k
        assertEquals(3, bars.size)
        assertEquals(8.0, bars.first().o, 0.0)
        assertEquals(11.0, bars.last().h, 0.0)
        assertEquals(90.0, bars.first().v, 0.0)
    }

    @Test
    fun refusesUnadjustedOrMalformedTencentPayloads() {
        val rawOnly = """{"data":{"sh688825":{"day":[["2026-11-16","8","9","10","7","90","810"]]}}}"""
        assertTrue(MktData.parseTencentKlines(rawOnly, "SH688825", "D").isEmpty())
        assertTrue(MktData.parseTencentKlines("not-json", "SH688825", "D").isEmpty())
    }
}
