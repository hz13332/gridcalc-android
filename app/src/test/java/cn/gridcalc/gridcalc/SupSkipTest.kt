package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「跳过第一支撑」选择规则（规格 `_verify_shots/_sup_skip/spec.md` §2.2 / §2.3 / §12.2）。
 *
 * 纯 JVM（不碰 Android），因为 [SupSkip] 的选择部分是无副作用的纯函数；
 * SP 读写入口（restore/set）需要 Context，归实机 M17 验证，不在单测范围。
 *
 * 记号：S = 支撑全集（高价 → 低价，不排序）；P = 现价；B = {p ∈ S | p < P}；
 *      F_off = 关态取 B 前两条；F_on = 开态先丢 B 第一条再取前两条。
 */
class SupSkipTest {

    @Test
    fun shownOffIsLegacyRule() {
        // 关态必须逐字等于改动前的「过滤现价下方 + 取前两条」（含现价上方永不显示）。
        assertEquals(listOf(8.0, 6.0), SupSkip.shown(listOf(10.0, 8.0, 6.0), 9.0, false))
        assertEquals(listOf(6.0), SupSkip.shown(listOf(10.0, 8.0, 6.0), 7.0, false))
        // 现价在全部支撑**下方**（支撑都在上方）⟹ 一条都不显示。
        assertEquals(emptyList<Double>(), SupSkip.shown(listOf(10.0, 8.0, 6.0), 5.0, false))
    }

    @Test
    fun shownOnSkipsFirstBelow() {
        // 开态跳过「现价下方第一条」，不是全局第一行。
        assertEquals(listOf(6.0), SupSkip.shown(listOf(10.0, 8.0, 6.0), 9.0, true))
        assertEquals(emptyList<Double>(), SupSkip.shown(listOf(10.0, 8.0, 6.0), 7.0, true))
        assertEquals(listOf(6.0, 4.0), SupSkip.shown(listOf(10.0, 8.0, 6.0, 4.0), 9.0, true))
    }

    @Test
    fun shownCoversBelowCountZeroToThreePlus() {
        val s = listOf(10.0, 8.0, 6.0, 4.0)
        // |B| = 0：现价 3 在全部支撑下方（支撑都在上方）⟹ 两态都空。
        assertEquals(emptyList<Double>(), SupSkip.shown(s, 3.0, false))
        assertEquals(emptyList<Double>(), SupSkip.shown(s, 3.0, true))
        // |B| = 1：现价 5 之下只有 4 ⟹ 关 [4] / 开空（被自己跳过）。
        assertEquals(listOf(4.0), SupSkip.shown(s, 5.0, false))
        assertEquals(emptyList<Double>(), SupSkip.shown(s, 5.0, true))
        // |B| = 2：现价 7 之下 [6,4] ⟹ 关两条 / 开只剩 [4]。
        assertEquals(listOf(6.0, 4.0), SupSkip.shown(s, 7.0, false))
        assertEquals(listOf(4.0), SupSkip.shown(s, 7.0, true))
        // |B| = 3：现价 9 之下 [8,6,4] ⟹ 关仍只 2 条 / 开 [6,4]（新第一/新第二）。
        assertEquals(listOf(8.0, 6.0), SupSkip.shown(s, 9.0, false))
        assertEquals(listOf(6.0, 4.0), SupSkip.shown(s, 9.0, true))
        // |B| = 4（≥3+）：现价 11 之下全在 ⟹ 关 [10,8] / 开 [8,6]，上限恒为 2。
        assertEquals(listOf(10.0, 8.0), SupSkip.shown(s, 11.0, false))
        assertEquals(listOf(8.0, 6.0), SupSkip.shown(s, 11.0, true))
    }

    @Test
    fun belowKeepsDiscoveryOrderAndStrictlyBelow() {
        // 不排序：即使 S 不是单调递减，B 也保持 S 的原顺序。
        assertEquals(listOf(8.0, 6.0), SupSkip.below(listOf(10.0, 8.0, 6.0), 9.0))
        assertEquals(listOf(8.0, 6.0), SupSkip.below(listOf(8.0, 10.0, 6.0), 9.0))
        // 严格小于：支撑等于现价不算「下方」（否则会画一条压在现价上的线）。
        assertEquals(emptyList<Double>(), SupSkip.below(listOf(8.0), 8.0))
    }

    @Test
    fun shownPairsCarriesBinsAndFallsBackToMinusOne() {
        assertEquals(
            listOf(6.0 to 0),
            SupSkip.shownPairs(listOf(10.0, 8.0, 6.0), listOf(2, 1, 0), 9.0, true)
        )
        // 索引不齐：档位记 -1（MktView 侧再用 0 until rows 过滤，自然不会高亮）。
        assertEquals(
            listOf(8.0 to -1, 6.0 to -1),
            SupSkip.shownPairs(listOf(10.0, 8.0, 6.0), listOf(2, 1), 9.0, false)
        )
    }

    @Test
    fun emptyStateDistinguishesSkippedFromMiss() {
        // 有值 ⟹ NONE。
        assertEquals(SupSkip.Empty.NONE, SupSkip.emptyState(1, 2, true))
        // |B| = 0：数据已到但腰斩法未命中，开/关都是 MISS（不是跳过的锅）。
        assertEquals(SupSkip.Empty.MISS, SupSkip.emptyState(0, 0, false))
        assertEquals(SupSkip.Empty.MISS, SupSkip.emptyState(0, 0, true))
        // 开 + |B| = 1：唯一一条被自己跳过 ⟹ SKIPPED。
        assertEquals(SupSkip.Empty.SKIPPED, SupSkip.emptyState(0, 1, true))
        // 关 + |B| = 1 不会空（关态取前两条，有 1 条）；若上游不同源传 0/1 也归 MISS。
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
