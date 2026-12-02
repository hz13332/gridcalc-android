package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「跳过第一支撑」选择规则：选择部分是无副作用的纯函数；SP 读写（restore/set）归实机验证。
 *
 * 记号 S=支撑线位、P=现价；B = {i | S[i] < P}（破位 = 跌破线本身，半量行门槛已作废）。
 * 屏上只画一条支撑 ⟹ shown/shownPairs 最多返回 1 条。
 */
class SupSkipTest {
    private fun shownAtLineBoundary(sup: List<Double>, cur: Double, skip: Boolean) =
        SupSkip.shown(sup, cur, skip)
    private fun belowAtLineBoundary(sup: List<Double>, cur: Double) =
        SupSkip.below(sup, cur)
    private fun shownPairsAtLineBoundary(sup: List<Double>, idx: List<Int>, cur: Double, skip: Boolean) =
        SupSkip.shownPairs(sup, idx, cur, skip)


    @Test
    fun shownOffIsLegacyRule() {
        assertEquals(listOf(8.0), shownAtLineBoundary(listOf(10.0, 8.0, 6.0), 9.0, false))
        assertEquals(listOf(6.0), shownAtLineBoundary(listOf(10.0, 8.0, 6.0), 7.0, false))
        assertEquals(emptyList<Double>(), shownAtLineBoundary(listOf(10.0, 8.0, 6.0), 5.0, false))
    }

    @Test
    fun shownOnSkipsFirstBelow() {
        // 开态跳过「现价下方第一条」，不是全局第一行。
        assertEquals(listOf(6.0), shownAtLineBoundary(listOf(10.0, 8.0, 6.0), 9.0, true))
        assertEquals(emptyList<Double>(), shownAtLineBoundary(listOf(10.0, 8.0, 6.0), 7.0, true))
        assertEquals(listOf(6.0), shownAtLineBoundary(listOf(10.0, 8.0, 6.0, 4.0), 9.0, true))
    }

    @Test
    fun shownCoversBelowCountZeroToThreePlus() {
        val s = listOf(10.0, 8.0, 6.0, 4.0)
        assertEquals(emptyList<Double>(), shownAtLineBoundary(s, 3.0, false))
        assertEquals(emptyList<Double>(), shownAtLineBoundary(s, 3.0, true))
        assertEquals(listOf(4.0), shownAtLineBoundary(s, 5.0, false))
        assertEquals(emptyList<Double>(), shownAtLineBoundary(s, 5.0, true))
        assertEquals(listOf(6.0), shownAtLineBoundary(s, 7.0, false))
        assertEquals(listOf(4.0), shownAtLineBoundary(s, 7.0, true))
        assertEquals(listOf(8.0), shownAtLineBoundary(s, 9.0, false))
        assertEquals(listOf(6.0), shownAtLineBoundary(s, 9.0, true))
        assertEquals(listOf(10.0), shownAtLineBoundary(s, 11.0, false))
        assertEquals(listOf(8.0), shownAtLineBoundary(s, 11.0, true))
    }

    @Test
    fun belowKeepsDiscoveryOrderAndStrictlyBelow() {
        // 不排序：即使 S 不是单调递减，B 也保持 S 的原顺序。
        assertEquals(listOf(8.0, 6.0), belowAtLineBoundary(listOf(10.0, 8.0, 6.0), 9.0))
        assertEquals(listOf(8.0, 6.0), belowAtLineBoundary(listOf(8.0, 10.0, 6.0), 9.0))
        // 严格小于：支撑等于现价不算「下方」（否则会画一条压在现价上的线）。
        assertEquals(emptyList<Double>(), belowAtLineBoundary(listOf(8.0), 8.0))
    }

    @Test
    fun shownPairsCarriesBinsAndFallsBackToMinusOne() {
        assertEquals(
            listOf(6.0 to 0),
            shownPairsAtLineBoundary(listOf(10.0, 8.0, 6.0), listOf(2, 1, 0), 9.0, true)
        )
        // 索引不齐：档位记 -1（MktView 侧再用 0 until rows 过滤，自然不会高亮）。
        assertEquals(
            listOf(8.0 to -1),
            shownPairsAtLineBoundary(listOf(10.0, 8.0, 6.0), listOf(2, 1), 9.0, false)
        )
    }

    @Test
    fun supportDiesOnlyWhenPriceBreaksTheLineItself() {
        // 破位只看线本身（半量行门槛已废）：线没跌破就必须上屏，否则绿线会退到更低的支撑。
        assertEquals(listOf(3538.30), SupSkip.shown(listOf(3538.30), 3728.00, false))
        // 价格正好压在线位：不算「现价下方」，不画线（避免把轨迹压在现价上）。
        assertEquals(emptyList<Double>(), SupSkip.shown(listOf(3538.30), 3538.30, false))
        // 真跌破（哪怕只差一分钱）才失效。
        assertEquals(emptyList<Double>(), SupSkip.shown(listOf(3538.30), 3538.29, false))
        assertEquals(listOf(13.0), SupSkip.shown(listOf(13.0), 18.5, false))
    }

    @Test
    fun emptyStateDistinguishesSkippedFromMiss() {
        assertEquals(SupSkip.Empty.NONE, SupSkip.emptyState(1, 2, true))
        // |B| = 0：数据已到但腰斩法未命中，开/关都是 MISS（不是跳过的锅）。
        assertEquals(SupSkip.Empty.MISS, SupSkip.emptyState(0, 0, false))
        assertEquals(SupSkip.Empty.MISS, SupSkip.emptyState(0, 0, true))
        // 开 + |B| = 1：唯一一条被自己跳过 ⟹ SKIPPED。
        assertEquals(SupSkip.Empty.SKIPPED, SupSkip.emptyState(0, 1, true))
        assertEquals(SupSkip.Empty.MISS, SupSkip.emptyState(0, 1, false))
        // |B| = 2 时开态至少还剩 1 条，不可能空；真传入则说明上游不同源 → 仍归 MISS。
        assertEquals(SupSkip.Empty.MISS, SupSkip.emptyState(0, 2, true))
    }

    @Test
    fun keySuffixOnlyWhenOn() {
        assertEquals("", SupSkip.keySuffix(false))
        assertEquals("|skip1", SupSkip.keySuffix(true))
        assertTrue(SupSkip.KEY_SUFFIX == "|skip1")
    }
}
