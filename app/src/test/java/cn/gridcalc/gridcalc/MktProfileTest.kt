package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression fixtures for the single VPVR support producer. */
class MktProfileTest {
    /** One zero-volume sentinel fixes the profile range to [1, 25]; every other bar sits in one exact row, so `volumeByRow` is deterministic. */
    private fun valleyFixture(): List<KLine> {
        val volumeByRow = listOf(
            1.0, 3.0, 2.0, 5.0, 3.0, 2.0, 1.0, 20.0,
            8.0, 6.0, 3.0, 5.0, 1.0, 2.0, 3.0, 6.0,
            8.0, 20.0, 60.0, 20.0, 30.0, 40.0, 70.0, 100.0
        )
        val sentinel = KLine(
            t = -1L, o = 1.5, h = 25.0, l = 1.0, c = 1.5,
            v = 0.0, qv = 0.0
        )
        val bars = volumeByRow.mapIndexed { row, volume ->
            val center = row + 1.5
            KLine(
                t = row.toLong(),
                o = center,
                h = center + 0.1,
                l = center - 0.1,
                c = center,
                v = volume,
                qv = volume * center
            )
        }
        return listOf(sentinel) + bars
    }

    @Test
    fun halfVolumeBandFindsItsMinimumAndOneRiseFindsSecondSupport() {
        val profile = MktData.profileOf(valleyFixture())

        // 半量命中行21、档内最低行19 ⟹ 首支撑=行19下沿20；一档上升识别后续局部峰（行18=60），继续吸附到谷底行12(下沿13)
        // 支撑价 = 命中档的**下沿**（原为中点）⟹ 期望值整体减去半档（本夹具 ww = 1.0）；暴露上限 2 → 3，只放宽条数（take(k) 前缀性质保证前两条值/序不变）
        assertTrue("valley supports=${profile.sup}", profile.sup.size in 2..3)
        assertEquals(20.0, profile.sup[0], 1e-9)
        assertEquals(13.0, profile.sup[1], 1e-9)
        assertEquals(profile.sup.size, profile.supBreakAt.size)
        assertEquals(22.0, profile.supBreakAt[0], 1e-9)
        assertEquals(18.0, profile.supBreakAt[1], 1e-9)
        if (profile.sup.size == 3) {
            // 生产顺序必须保持「高价 → 低价」单调递减（SupSkip 不再排序，靠生产侧保证）。
            assertTrue("valley supports must stay high-to-low: ${profile.sup}",
                profile.sup[2] < profile.sup[1])
        }
        assertTrue(kotlin.math.abs(profile.sup[0] - 22.5) > 1e-9)
    }

    @Test
    fun segSupportTakesTheHalfVolumeBarUpperEdge() {
        val profile = MktData.profileOf(valleyFixture())

        // 行情页两版 K 线，分段吸筹那版取**腰斩柱上沿**（不是命中档下沿）；本夹具 ww = 1.0 ⟹ 上沿 = 同一腰斩柱下沿 + 1
        assertEquals(profile.supBreakAt.size, profile.supSegUpper.size)
        assertEquals(profile.supBreakAt.size, profile.supBreakIdx.size)
        profile.supBreakAt.forEachIndexed { i, lower ->
            assertEquals(lower + 1.0, profile.supSegUpper[i], 1e-9)
        }
        // 腰斩柱档位号就是半量命中那一档（首条 21、第二条 17），与吸附到谷底的 supIdx 不同。
        assertEquals(21, profile.supBreakIdx[0])
        assertEquals(17, profile.supBreakIdx[1])
        assertEquals(23.0, profile.supSegUpper[0], 1e-9)
        assertEquals(19.0, profile.supSegUpper[1], 1e-9)
        // 同候选、取上边 ⟹ 分段口径的线严格高于网格口径（20.0 = 谷底行 19 的下沿）。
        assertTrue(profile.supSegUpper[0] > profile.sup[0])
    }

    @Test
    fun supportDiesByItsOwnLineNotByTheHalfVolumeRow() {
        val profile = MktData.profileOf(valleyFixture())
        val support = profile.sup.take(2)

        // R4：只要线位还在现价下方就算有效（半量行不再是失效门槛）；屏上只画一条支撑 ⟹ shown 最多一条
        assertEquals(listOf(20.0), SupSkip.shown(support, 23.0, false))
        // 现价 18.5 已跌破第一条线 20 ⟹ 只剩 13（13 < 18.5，未破）；线本身守住就继续有效，跌破（12.5 < 13）才失效
        assertEquals(listOf(13.0), SupSkip.shown(support, 18.5, false))
        assertEquals(listOf(13.0), SupSkip.shown(listOf(support[1]), 13.5, false))
        assertEquals(emptyList<Double>(), SupSkip.shown(listOf(support[1]), 12.5, false))
        assertEquals(profile.sup.size, profile.supBreakAt.size)
    }

    /** 黄金 XAUUSD 月线 31 根（东财 `101.GC00Y`，klt=103，= 用户实报的那个窗口）。 */
    private fun goldMonthly31Fixture(): List<KLine> = listOf(
        doubleArrayOf(2298.2, 2454.2, 2285.2, 2347.7, 4643791.0),
        doubleArrayOf(2348.0, 2406.7, 2304.2, 2336.9, 3271808.0),
        doubleArrayOf(2336.2, 2496.6, 2327.4, 2493.4, 4476954.0),
        doubleArrayOf(2493.4, 2570.4, 2403.8, 2536.0, 3924961.0),
        doubleArrayOf(2536.0, 2708.7, 2502.7, 2656.4, 3712065.0),
        doubleArrayOf(2656.1, 2801.8, 2618.8, 2754.1, 3898603.0),
        doubleArrayOf(2754.0, 2772.4, 2541.5, 2673.9, 4138280.0),
        doubleArrayOf(2673.8, 2761.3, 2596.7, 2639.3, 2958205.0),
        doubleArrayOf(2641.0, 2862.9, 2624.6, 2831.5, 3765900.0),
        doubleArrayOf(2846.5, 2974.0, 2802.2, 2867.3, 3472051.0),
        doubleArrayOf(2872.0, 3162.0, 2866.3, 3157.4, 3722397.0),
        doubleArrayOf(3157.3, 3509.9, 2970.4, 3299.2, 5189160.0),
        doubleArrayOf(3299.0, 3448.2, 3123.3, 3313.1, 4769817.0),
        doubleArrayOf(3323.0, 3476.3, 3250.5, 3315.0, 3916799.0),
        doubleArrayOf(3315.7, 3451.7, 3290.2, 3342.3, 3950582.0),
        doubleArrayOf(3342.7, 3534.1, 3331.4, 3516.1, 3438976.0),
        doubleArrayOf(3517.9, 3899.2, 3506.0, 3887.6, 4942244.0),
        doubleArrayOf(3887.7, 4398.0, 3842.8, 4013.4, 7663589.0),
        doubleArrayOf(4001.0, 4263.1, 3935.7, 4256.4, 4382576.0),
        doubleArrayOf(4258.5, 4584.0, 4194.0, 4332.1, 4379350.0),
        doubleArrayOf(4340.0, 5626.8, 4319.7, 4907.5, 5773607.0),
        doubleArrayOf(4816.0, 5299.0, 4423.2, 5296.4, 3052011.0),
        doubleArrayOf(5360.0, 5434.1, 4100.0, 4699.6, 4157435.0),
        doubleArrayOf(4698.4, 4917.7, 4522.2, 4636.0, 2721142.0),
        doubleArrayOf(4636.9, 4783.4, 4395.6, 4569.9, 2719931.0),
        doubleArrayOf(4575.2, 4577.3, 3955.4, 4021.8, 2938290.0),
        doubleArrayOf(4025.0, 4215.5, 3963.0, 4098.6, 2816410.0),
        doubleArrayOf(4135.2, 4755.0, 4074.0, 4497.3, 3346125.0),
        doubleArrayOf(4498.7, 4558.5, 4143.1, 4189.1, 3712475.0),
        doubleArrayOf(4190.1, 4259.0, 3879.3, 3884.9, 3206504.0),
        doubleArrayOf(3890.0, 4157.7, 3694.5, 3737.8, 2387003.0),
    ).mapIndexed { i, b -> KLine(i.toLong(), b[0], b[1], b[2], b[3], b[4], 0.0) }

    @Test
    fun goldMonthly31KeepsSupport353830BecauseItsLineIsNotBroken() {
        val profile = MktData.profileOf(goldMonthly31Fixture())
        val cur = profile.ks.last().c

        // 用户实报：现价 3728~3738 之间波动，但**从未跌破** 3538.30 这条支撑线（其上方半量行 3816.77 早已被穿过 —— R3 曾据此把整条支撑判死，绿线退到 2981.37）
        assertEquals(listOf(3538.30, 2981.37), profile.sup.map { Math.round(it * 100) / 100.0 })
        assertEquals(3816.77, profile.supBreakAt[0], 0.5)    // R3 曾拿这条当失效门槛
        assertTrue("half-row ${profile.supBreakAt[0]} must sit above support ${profile.sup[0]}",
            profile.supBreakAt[0] > profile.sup[0])

        // R4：线没被跌破 ⟹ 它就是屏幕第一支撑；距支撑 = 5.34%（旧口径显示 2981.37 ⟹ 20.2%，正是用户报的错值）
        val shown = SupSkip.shown(profile.sup, cur, false)
        assertEquals(3538.30, shown.first(), 0.01)
        assertEquals(5.34, (cur - shown.first()) / cur * 100, 0.05)
        // 开「跳过第一支撑」回到原第二支撑；真跌破 3538.30 之后它才让位
        assertEquals(2981.37, SupSkip.shown(profile.sup, cur, true).single(), 0.01)
        assertEquals(2981.37, SupSkip.shown(profile.sup, 3538.29, false).first(), 0.01)
    }

    /** Cached emulator sample for Intel's monthly window shown in the report (2025-08..2026-10). */
    private fun intcMonthly15Fixture(): List<KLine> {
        val bars = listOf(
            doubleArrayOf(19.5, 26.53, 18.965, 24.35, 2840.62461),
            doubleArrayOf(23.88, 36.3, 23.68, 33.55, 2703.39582),
            doubleArrayOf(33.53, 42.48, 33.5, 39.99, 2783.04431),
            doubleArrayOf(40.25, 40.59, 32.89, 40.56, 1483.64984),
            doubleArrayOf(39.86, 44.02, 34.95, 36.9, 1627.53612),
            doubleArrayOf(37.77, 54.6, 37.76, 46.47, 2945.80551),
            doubleArrayOf(45.63, 51.49, 42.88, 45.61, 1719.65706),
            doubleArrayOf(44.2, 49.17, 40.63, 44.13, 1882.86062),
            doubleArrayOf(45.0, 95.69, 44.98, 94.48, 2876.53754),
            doubleArrayOf(93.2, 132.75, 92.61, 114.68, 2841.52235),
            doubleArrayOf(109.43, 142.35, 98.33, 139.63, 2759.76637),
            doubleArrayOf(135.0, 135.7399, 81.79, 90.2, 2573.33001),
            doubleArrayOf(88.4, 107.57, 85.14, 89.51, 2105.72197),
            doubleArrayOf(86.84, 127.44, 85.72, 120.23, 2259.00474),
            doubleArrayOf(118.73, 126.0, 63.2001, 65.76, 2526.56971)
        )
        return bars.mapIndexed { i, b ->
            KLine(t = i.toLong(), o = b[0], h = b[1], l = b[2], c = b[3], v = b[4], qv = 0.0)
        }
    }

    @Test
    fun intcFirstSupportIsExcludedAfterHalfVolumeBreak() {
        val profile = MktData.profileOf(intcMonthly15Fixture())
        val cur = profile.ks.last().c
        val below = SupSkip.shown(profile.sup, cur, false)

        assertEquals(54.95, profile.sup[0], 1.0)
        // R4：这个收盘在半量行之下但**没有跌破 54.95 这条线** ⟹ 它必须继续上屏。
        assertTrue("cur=$cur sup=${profile.sup}", cur > profile.sup[0])
        assertEquals(54.95, below.first(), 1.0)
    }

    /** Emulator cache sample for BAC monthly 20 (2025-03..2026-10). */
    private fun bacMonthly20Fixture(): List<KLine> {
        val bars = listOf(
            doubleArrayOf(46.21, 46.96, 39.18, 41.73, 936.5171),
            doubleArrayOf(41.32, 41.97, 33.065, 39.88, 1359.33407),
            doubleArrayOf(39.82, 45.14, 39.58, 44.13, 822.88254),
            doubleArrayOf(43.88, 47.67, 43.36, 47.32, 775.78375),
            doubleArrayOf(47.02, 49.305, 45.01, 47.27, 906.38974),
            doubleArrayOf(46.36, 50.9175, 44.75, 50.74, 728.38743),
            doubleArrayOf(50.22, 52.88, 48.875, 51.59, 754.23972),
            doubleArrayOf(51.3, 53.64, 48.525, 53.45, 762.97058),
            doubleArrayOf(53.26, 54.69, 50.695, 53.65, 712.12701),
            doubleArrayOf(53.5, 56.545, 52.97, 55.0, 799.39715),
            doubleArrayOf(55.03, 57.55, 51.31, 53.2, 792.43737),
            doubleArrayOf(53.2, 56.87, 49.32, 49.83, 844.4127),
            doubleArrayOf(48.78, 50.51, 46.115, 48.75, 973.41794),
            doubleArrayOf(49.7, 55.4, 48.16, 53.46, 688.85842),
            doubleArrayOf(53.69, 54.2, 49.3, 51.6, 730.89361),
            doubleArrayOf(51.31, 59.195, 50.85, 56.98, 807.37181),
            doubleArrayOf(57.13, 62.985, 56.845, 61.95, 740.37806),
            doubleArrayOf(62.26, 65.225, 61.101, 61.94, 600.78062),
            doubleArrayOf(61.97, 63.83, 54.385, 54.43, 767.18232),
            doubleArrayOf(53.91, 54.93, 49.255, 50.01, 916.99691)
        )
        return bars.mapIndexed { i, b ->
            KLine(t = i.toLong(), o = b[0], h = b[1], l = b[2], c = b[3], v = b[4], qv = 0.0)
        }
    }

    @Test
    fun bacMonthlyFirstSupportBelowMarketShouldBeNear4298() {
        val profile = MktData.profileOf(bacMonthly20Fixture())
        val below = SupSkip.shown(profile.sup, profile.ks.last().c, false)
        assertTrue("BAC M20 supports=${profile.sup}", below.isNotEmpty())
        assertEquals(
            "BAC M20 first support below close; supports=${profile.sup}; lo=${profile.lo}; hi=${profile.hi}; rv=${profile.rv.joinToString()}",
            42.98, below.first(), 1.0
        )
    }

    /** Emulator cache sample for SK Hynix monthly 15 (2025-09..2026-11, Naver, USD). */
    private fun skHynixMonthly15Fixture(): List<KLine> {
        val bars = listOf(
            doubleArrayOf(194.34, 272.6, 190.97, 260.25, 77.665167),
            doubleArrayOf(262.87, 433.62, 262.87, 418.64, 78.257169),
            doubleArrayOf(417.14, 483.8, 375.21, 396.92, 99.170969),
            doubleArrayOf(405.91, 493.53, 393.18, 487.54, 66.23135),
            doubleArrayOf(487.54, 697.24, 484.55, 680.76, 97.117009),
            doubleArrayOf(651.55, 823.05, 592.39, 794.6, 77.055002),
            doubleArrayOf(765.39, 793.85, 603.62, 604.37, 101.969986),
            doubleArrayOf(662.04, 994.56, 612.61, 963.1, 87.54028),
            doubleArrayOf(1002.79, 1781.66, 998.3, 1747.21, 111.814486),
            doubleArrayOf(1721.75, 2237.0, 1389.23, 1984.62, 120.577004),
            doubleArrayOf(1995.85, 2039.29, 933.14, 1286.63, 147.738451),
            doubleArrayOf(1229.71, 1342.05, 1028.26, 1253.68, 86.965493),
            doubleArrayOf(1247.69, 1449.15, 1166.81, 1335.31, 64.693086),
            doubleArrayOf(1319.58, 1389.23, 876.98, 1041.74, 72.323857),
            doubleArrayOf(1049.97, 1121.87, 1040.24, 1108.39, 2.506114)
        )
        return bars.mapIndexed { i, b ->
            KLine(t = i.toLong(), o = b[0], h = b[1], l = b[2], c = b[3], v = b[4], qv = 0.0)
        }
    }

    /** 第二支撑曾被"底部量墙"带到底部（用户实报：应≈536，实际画到 282/318）：峰必须是第一段爬升的第一个局部高点，而不是一路遇到的更高量柱。 */
    @Test
    fun skHynixSecondSupportStaysNearFirstNotAtProfileBottom() {
        val profile = MktData.profileOf(skHynixMonthly15Fixture())
        assertTrue("SKHX M15 supports=${profile.sup}", profile.sup.size in 2..3)
        // 档位下沿口径（原中点 915.6 / 574.6，各减半档 ww/2 ≈ 42.6）
        assertEquals(873.0, profile.sup[0], 1.0)
        assertEquals("SKHX second support; supports=${profile.sup}", 532.0, profile.sup[1], 1.0)
        if (profile.sup.size == 3) {
            assertTrue("SKHX supports must stay high-to-low: ${profile.sup}",
                profile.sup[2] < profile.sup[1])
        }
        // 底部量墙那一档（约 318）绝不能再被当成第二支撑
        assertTrue("SKHX second support=${profile.sup[1]}", profile.sup[1] > 400.0)
    }

    /** Eastmoney 101.HG00Y klt=103, lmt=16 snapshot fetched 2026-11-17. */
    private fun copperMonthly16Fixture(): List<KLine> {
        val bars = listOf(
            doubleArrayOf(4.4330, 4.5940, 4.3640, 4.5850, 565883.0),
            doubleArrayOf(4.5920, 4.9395, 4.5255, 4.8775, 669830.0),
            doubleArrayOf(4.8790, 5.2790, 4.8160, 5.1140, 1062916.0),
            doubleArrayOf(5.1000, 5.3095, 4.8880, 5.2780, 859045.0),
            doubleArrayOf(5.2825, 5.9235, 5.2235, 5.6940, 1004499.0),
            doubleArrayOf(5.6970, 6.5830, 5.6680, 5.9670, 1452780.0),
            doubleArrayOf(5.9050, 6.1410, 5.5640, 6.0610, 991477.0),
            doubleArrayOf(6.0150, 6.0955, 5.2460, 5.6520, 1023684.0),
            doubleArrayOf(5.6480, 6.1515, 5.5130, 6.0275, 886353.0),
            doubleArrayOf(6.0270, 6.7160, 5.8200, 6.3940, 913197.0),
            doubleArrayOf(6.3900, 6.6980, 5.9240, 6.2470, 1037286.0),
            doubleArrayOf(6.2520, 6.5670, 6.0625, 6.5075, 806090.0),
            doubleArrayOf(6.5530, 6.8665, 6.3700, 6.6890, 932385.0),
            doubleArrayOf(6.6905, 6.9285, 6.3445, 6.6400, 920255.0),
            doubleArrayOf(6.6380, 6.7890, 6.3715, 6.5095, 884661.0),
            doubleArrayOf(6.4900, 6.5820, 5.9575, 5.9690, 662617.0)
        )
        return bars.mapIndexed { i, b ->
            KLine(t = i.toLong(), o = b[0], h = b[1], l = b[2], c = b[3], v = b[4], qv = 0.0)
        }
    }

    @Test
    fun copperMonthly16SnapshotShowsTwoUnbrokenSupportsBelowClose() {
        val profile = MktData.profileOf(copperMonthly16Fixture())

        assertEquals(3, profile.sup.size)
        assertEquals(6.180520833333333, profile.sup[0], 1e-9)
        assertEquals(5.3256875, profile.sup[1], 1e-9)
        assertEquals(4.6845625, profile.sup[2], 1e-9)
        assertEquals(5.432541666666666, profile.supBreakAt[1], 1e-9)
        val rowAt612 = ((6.12 - profile.lo) / ((profile.hi - profile.lo) / 24)).toInt()
        val pocVolume = profile.rv.maxOrNull() ?: error("profile has no volume rows")
        assertEquals(16, rowAt612)
        assertTrue("6.12 row should remain a high-volume row", profile.rv[rowAt612] >= pocVolume * 0.75)
        assertEquals(
            listOf(5.3256875),
            SupSkip.shown(profile.sup, profile.ks.last().c, false)
        )
    }

    /** Nasdaq MSTR monthly 16 bars, aggregated from daily history fetched 2026-11-17. */
    private fun mstrMonthly16NasdaqFixture(): List<KLine> = listOf(
        doubleArrayOf(390.405, 414.36, 325.56, 334.41, 247073261.0),
        doubleArrayOf(334.93, 358.25, 292.36, 322.21, 237654763.0),
        doubleArrayOf(332.47, 365.21, 254.0, 269.51, 272996132.0),
        doubleArrayOf(264.19, 270.36, 166.01, 177.18, 340788142.0),
        doubleArrayOf(168.26, 198.3999, 151.42, 151.95, 437837866.0),
        doubleArrayOf(154.59, 190.2, 139.3601, 149.71, 442295960.0),
        doubleArrayOf(139.765, 147.8751, 104.165, 129.5, 485456410.0),
        doubleArrayOf(129.135, 152.27, 117.75, 124.8, 460163160.0),
        doubleArrayOf(126.18, 183.25, 116.4, 165.45, 392290560.0),
        doubleArrayOf(170.8, 197.0, 144.3, 159.09, 302068031.0),
        doubleArrayOf(148.465, 153.87, 81.81, 86.93, 581614960.0),
        doubleArrayOf(87.695, 104.7799, 86.2, 93.28, 391963170.0),
        doubleArrayOf(92.01, 139.78, 90.93, 132.94, 528143600.0),
        doubleArrayOf(128.03, 171.19, 121.38, 153.09, 490921270.0),
        doubleArrayOf(153.825, 170.17, 124.06, 130.51, 422892560.0),
        doubleArrayOf(132.22, 146.07, 101.7, 103.03, 187678110.0)
    ).mapIndexed { i, b -> KLine(i.toLong(), b[0], b[1], b[2], b[3], b[4], 0.0) }

    /** Nasdaq BABA monthly 16 bars, aggregated from daily history fetched 2026-11-17. */
    private fun babaMonthly16NasdaqFixture(): List<KLine> = listOf(
        doubleArrayOf(118.06, 136.65, 116.11, 135.0, 304455370.0),
        doubleArrayOf(134.47, 182.15, 130.06, 178.73, 530161130.0),
        doubleArrayOf(179.98, 192.67, 157.25, 170.43, 392249480.0),
        doubleArrayOf(168.31, 170.55, 148.64, 157.3, 282415365.0),
        doubleArrayOf(160.5, 164.8499, 145.64, 146.58, 172189108.0),
        doubleArrayOf(152.62, 181.1, 145.27, 169.56, 309164312.0),
        doubleArrayOf(167.98, 169.56, 143.33, 144.11, 170796911.0),
        doubleArrayOf(139.19, 143.0, 121.16, 125.46, 274878104.0),
        doubleArrayOf(125.48, 143.78, 117.93, 131.88, 201649615.0),
        doubleArrayOf(131.755, 146.87, 123.43, 124.22, 253671763.0),
        doubleArrayOf(124.2, 134.09, 91.99, 95.98, 273704517.0),
        doubleArrayOf(95.6, 122.585, 95.19, 122.25, 267244082.0),
        doubleArrayOf(126.6, 132.57, 113.93, 114.02, 271105395.0),
        doubleArrayOf(112.175, 120.4, 106.64, 107.54, 173297661.0),
        doubleArrayOf(108.01, 112.73, 97.4828, 98.04, 185676589.0),
        doubleArrayOf(101.98, 111.17, 90.57, 90.62, 139930316.0)
    ).mapIndexed { i, b -> KLine(i.toLong(), b[0], b[1], b[2], b[3], b[4], 0.0) }

    @Test
    fun currentMstrAndBabaMonthly16WindowsHaveOneSupportBelowClose() {
        val mstr = MktData.profileOf(mstrMonthly16NasdaqFixture())
        val baba = MktData.profileOf(babaMonthly16NasdaqFixture())
        val mstrBelow = SupSkip.below(mstr.sup, mstr.ks.last().c)
        val babaBelow = SupSkip.below(baba.sup, baba.ks.last().c)

        assertEquals(1, mstrBelow.size)
        assertEquals(81.81, mstrBelow.single(), 1e-8)
        assertEquals(1, babaBelow.size)
        assertEquals(90.57, babaBelow.single(), 1e-8)
        // 裁定：爆仓价 = 唯一支撑 × (1 − 步长阈值 × 3) ⟹ 单支撑也能算出来（旧口径取「第二支撑」时这两个窗口才为 null）
        assertEquals(81.81 * (1.0 - 0.05 * 3.0), liqLineFromSupport(mstrBelow.single(), 0.05)!!, 1e-8)
        assertEquals(90.57 * (1.0 - 0.05 * 3.0), liqLineFromSupport(babaBelow.single(), 0.05)!!, 1e-8)
    }

    @Test
    fun sameCollectionIsStableAndDifferentCollectionChangesSupport() {
        val fixture = valleyFixture()
        val first = MktData.profileOf(fixture)
        val repeat = MktData.profileOf(fixture)
        assertEquals(first.sup, repeat.sup)

        val changed = fixture.dropLast(3)
        val changedProfile = MktData.profileOf(changed)
        assertNotEquals(first.sup, changedProfile.sup)
    }
}
