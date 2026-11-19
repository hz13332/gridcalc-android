package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Single-leg invariant for supported markets: US → Nasdaq, Korea → Naver, A/H → Tencent,
 * crypto → Binance, metals/commodities → Eastmoney. No second source or fallback is allowed.
 * This test pins leg names and counts so market routing changes are explicit.
 */
class MktDataLegsTest {

    @Test
    fun everyMarketHasExactlyOneLeg() {
        assertEquals(listOf("BN"), MktData.cryptoLegs("BTCUSDT"))
        assertEquals(1, MktData.cryptoLegs("BTCUSDT").size)

        assertEquals(listOf("Nasdaq"), MktData.legNames("AAPL"))
        assertEquals(listOf("Naver"), MktData.legNames("000660"))
        assertEquals(listOf("Tencent"), MktData.legNames("SH688825"))
        assertEquals(listOf("Tencent"), MktData.legNames("00700"))
        // ⚠ 屏上这个名字就是「东财」（t14 实测 mkt_srcname=[东财 · 收盘]）；
        //   vendorName 里另有一个 "ED"→"东方财富" 的映射，但金属腿的 srcKey 用的是中文字面
        //   「东财」，所以这里断言的是**用户真正看到的名字**，不是 R6 里凭印象写的那个。
        assertEquals(listOf("东财"), MktData.legNames("XAUUSD"))
        for (s in listOf("AAPL", "000660", "SH688825", "00700", "XAUUSD", "BTCUSDT")) {
            assertEquals("$s 必须只有一条腿", 1, MktData.legNames(s).size)
        }
    }

    @Test
    fun singleLegSurvivesAliasesAndCase() {
        // 大小写/别名入口也必须是同一条腿（别在归一化里漏出第二腿）。
        assertEquals(listOf("Nasdaq"), MktData.legNames("aapl"))
        assertEquals(listOf("东财"), MktData.legNames("xauusd"))
        assertEquals(listOf("BN"), MktData.cryptoLegs("btcusdt"))
        assertEquals(1, MktData.legNames("NG=F").size)   // 天然气别名 → NG00Y（东财单腿）
    }
}
