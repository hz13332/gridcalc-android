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
    fun parsesHongKongDayRowsWithoutAmountColumn() {
        val payload = """
            {"data":{"hk00700":{"day":[
              ["2026-11-18","400.0","410.0","415.0","398.0","100"],
              ["2026-11-16","390.0","395.0","400.0","385.0","90"],
              ["2026-11-17","395.0","400.0","405.0","390.0","95"]
            ]}}}
        """.trimIndent()
        val bars = MktData.parseTencentKlines(payload, "00700", "D").single().k
        assertEquals(3, bars.size)
        assertEquals(390.0, bars.first().o, 0.0)
        assertEquals(415.0, bars.last().h, 0.0)
        assertEquals(0.0, bars.first().qv, 0.0)
    }

    @Test
    fun rejectsMalformedPresentTencentAmount() {
        val malformed = payloadWithRows("SH688825", listOf(
            listOf("2026-11-01", "10", "11", "12", "9", "100", "not-a-number"),
            listOf("2026-11-02", "11", "12", "13", "10", "110", "bad"),
            listOf("2026-11-03", "12", "13", "14", "11", "120", "bad")
        ))
        assertTrue(MktData.parseTencentKlines(malformed, "SH688825", "D").isEmpty())
    }

    @Test
    fun acceptsTencentDayFallbackForAshareAndRejectsMalformedPayloads() {
        val dayOnly = """
            {"data":{"sh688825":{"day":[
              ["2026-11-16","8","9","10","7","90"],
              ["2026-11-17","9","9.5","10.5","8.5","95"],
              ["2026-11-18","9.5","10","11","9","100"]
            ]}}}
        """.trimIndent()
        val bars = MktData.parseTencentKlines(dayOnly, "SH688825", "D").single().k
        assertEquals(3, bars.size)
        assertEquals(8.0, bars.first().o, 0.0)
        assertEquals(11.0, bars.last().h, 0.0)
        assertTrue(MktData.parseTencentKlines("not-json", "SH688825", "D").isEmpty())
    }

    private fun payloadWithRows(symbol: String, rows: List<List<String>>): String {
        val body = rows.joinToString(",") { row ->
            "[" + row.joinToString(",") { "\"" + it + "\"" } + "]"
        }
        return "{\"data\":{\"${symbol.lowercase()}\":{\"day\":[${body}]}}}"
    }
}
