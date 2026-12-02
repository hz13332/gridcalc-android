package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 自选距离缓存键分模式契约：关态键逐字等于 `type|SYM|tf|n`，开态只在末尾追加 `|skip1`；`canonicalKey` 只规范第 2 段。
 */
class FavDistKeyTest {

    @Test
    fun offKeyStaysByteIdenticalToLegacy() {
        assertEquals("cmdty|NG00Y|M|20", FavDist.key("NATGAS", "M", 20, false))
        // 默认形参 = 当前模式；JVM 单测里 SupSkip 默认关 ⟹ 与显式 false 同值。
        assertEquals("cmdty|NG00Y|M|20", FavDist.key("NATGAS", "M", 20))
    }

    @Test
    fun onKeyAppendsModeSuffixOnly() {
        assertEquals("cmdty|NG00Y|M|20|skip1", FavDist.key("NATGAS", "M", 20, true))
    }

    @Test
    fun canonicalKeyPreservesModeSuffix() {
        assertEquals(
            "cmdty|NG00Y|M|20|skip1",
            FavDist.canonicalKey("cmdty|NG=F|M|20|skip1")
        )
        // 关态旧键的规范化结果不变。
        assertEquals("cmdty|NG00Y|M|20", FavDist.canonicalKey("cmdty|NG=F|M|20"))
    }
}
