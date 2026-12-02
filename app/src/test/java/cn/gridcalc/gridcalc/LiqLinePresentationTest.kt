package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 爆仓价 = 该品种支撑线价格 × (1 − 该品种步长阈值 × 3)，只认屏上那一条支撑；阈值没到 / 不合法 ⟹ 无爆仓价。
 * 「强平价」是引擎按杠杆算的 liquidation price，与爆仓价不是一个数；危险（红）判据 = 强平价 > 爆仓价。
 *
 * 本文件只钉纯函数那一半（公式 + 危险判据）；屏上接线在 View 层，本仓库无单测手段 ⟹ 覆盖缺口。
 */
class LiqLinePresentationTest {
    @Test
    fun liqLineIsSupportTimesOneMinusThreeSteps() {
        assertEquals(85.0, liqLineFromSupport(100.0, 0.05)!!, 1e-9)
        assertEquals(73.45, liqLineFromSupport(100.0, 0.0885)!!, 1e-9)
    }

    @Test
    fun liqLineIsNullWithoutSupportOrThreshold() {
        assertNull(liqLineFromSupport(null, 0.05))
        assertNull(liqLineFromSupport(100.0, null))
        assertNull(liqLineFromSupport(0.0, 0.05))
        assertNull(liqLineFromSupport(-1.0, 0.05))
        // 阈值不合法（0 / 负 / ≥ 1/3）⟹ 算不出线
        assertNull(liqLineFromSupport(100.0, 0.0))
        assertNull(liqLineFromSupport(100.0, -0.1))
        assertNull(liqLineFromSupport(100.0, 1.0 / 3.0))
    }

    @Test
    fun lineShowsWhenLiquidationPriceIsAboveMarketLine() {
        val line = liquidationLinePresentation(
            liqNow = 162_650.00,
            marketLiqLine = 2_923.81,
        )

        assertNotNull(line)
        assertEquals(2_923.81, line!!.liqLine, 0.0)
        assertTrue(line.exceeded)
    }

    @Test
    fun lineIsHiddenWhenThereIsNoMarketLine() {
        assertNull(liquidationLinePresentation(4_000.00, null))
    }

    @Test
    fun lineIsHiddenWhenTheModelHasNoLiquidationPrice() {
        assertNull(liquidationLinePresentation(null, 2_923.81))
    }

    @Test
    fun lineIsNotExceededWhenLiquidationPriceIsBelowLine() {
        val line = liquidationLinePresentation(2_800.00, 2_923.81)

        assertNotNull(line)
        assertFalse(line!!.exceeded)
    }

    @Test
    fun liqPriceAndStrongLiqAreDifferentNumbersAndDangerComparesThem() {
        val liqPrice = liqLineFromSupport(100.0, 0.05)!!
        assertEquals(85.0, liqPrice, 1e-9)
        // 强平价 = 引擎按杠杆算的 liquidation price，这里取 90（高于爆仓价）
        val strong = 90.0
        // 危险（红）= 强平价 > 爆仓价。
        assertTrue(liquidationLinePresentation(strong, liqPrice)!!.exceeded)
        assertFalse(liquidationLinePresentation(liqPrice, strong)!!.exceeded)
    }
}
