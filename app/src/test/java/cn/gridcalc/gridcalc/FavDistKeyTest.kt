package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 自选距离缓存键的**分模式**契约（规格 §9.2 / §12.2）。
 *
 * 硬约束（`MktDataAliasTest.kt:40-41` 钉着，本批**不许改**它）：
 *  - 关态键逐字等于改动前 `type|SYM|tf|n`；
 *  - 开态只在末尾追加 `|skip1`；
 *  - `canonicalKey` 只规范第 2 段，模式后缀按 `drop(2).joinToString("|")` 原样保留。
 *
 * 纯 JVM：`FavDist.key` / `canonicalKey` 只拼字符串，不碰网络与 Android 存储。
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
