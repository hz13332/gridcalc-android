package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Test

/** 支持市场的单腿不变量：US→Nasdaq、韩→Naver、A/H→Tencent、加密→Binance、金属→东财；不许第二源或兜底。 */
class MktDataLegsTest {

    @Test
    fun everyMarketHasExactlyOneLeg() {
        assertEquals(listOf("BN"), MktData.cryptoLegs("BTCUSDT"))
        assertEquals(1, MktData.cryptoLegs("BTCUSDT").size)

        assertEquals(listOf("Nasdaq"), MktData.legNames("AAPL"))
        assertEquals(listOf("Naver"), MktData.legNames("000660"))
        assertEquals(listOf("Tencent"), MktData.legNames("SH688825"))
        assertEquals(listOf("Tencent"), MktData.legNames("00700"))
        // 金属腿 srcKey 用中文字面「东财」：断言的是用户看到的名字，不是 vendorName 里 "ED" 的映射。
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
