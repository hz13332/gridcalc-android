package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StepThresholdRankTest {
    @Test
    fun usesFortiethLargestAbsoluteChangeFromLastFourHundredChanges() {
        val recent = mutableListOf<Double>()
        var px = 100.0
        recent.add(px)
        for (i in 0 until 400) {
            val magnitude = 0.0001 * (400 - i)
            val change = if (i % 7 == 0) -magnitude else magnitude
            px *= 1.0 + change
            recent.add(px)
        }
        val closes = List(64) { 10.0 + it * 0.01 } + recent

        assertEquals(0.0361, MktData.stepThreshold(closes)!!, 1e-9)
    }

    @Test
    fun returnsNullWhenFewerThanFourHundredOneCloses() {
        assertNull(MktData.stepThreshold(List(400) { 100.0 + it }))
    }

    /** 501 根里只有最近 401 根参与计算：被丢掉的老根不许影响结果。 */
    @Test
    fun ignoresClosesOlderThanTheLastFourHundredOne() {
        val recent = mutableListOf<Double>()
        var px = 100.0
        recent.add(px)
        for (i in 0 until 400) {
            val magnitude = 0.0001 * (400 - i)
            val change = if (i % 7 == 0) -magnitude else magnitude
            px *= 1.0 + change
            recent.add(px)
        }
        // 更老 100 根连续 +50%（合计 501 根）；若全用上，0.5 会霸占降序前 99 名 ⟹ 第 40 名必挂。
        val older = List(100) { 100.0 * Math.pow(1.5, it.toDouble()) }
        val closes = older + recent

        assertEquals(501, closes.size)
        assertEquals(0.0361, MktData.stepThreshold(closes)!!, 1e-9)
    }

    /** 口径是「400 个日涨跌幅」而非「400 根收盘」：401 根收盘给出 400 个涨跌幅 ⟹ 边界钉死在 401。 */
    @Test
    fun computesFromExactlyFourHundredOneCloses() {
        // 401 根、每根相对前一根都 +0.1% ⟹ 400 个涨跌幅全是 0.001，第 40 大也是 0.001。
        val closes = List(401) { 100.0 * Math.pow(1.001, it.toDouble()) }
        assertEquals(401, closes.size)
        assertEquals(0.001, MktData.stepThreshold(closes)!!, 1e-12)
    }
}
