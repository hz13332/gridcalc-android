package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 自选排序键迁移：白名单只有 `dist` / `step`；旧 `gain:*` / `ratio:*` / `off` 一律迁成 `dist:desc`。
 * 任何坏值 / 异常都落到 `dist:desc` —— 绝不返回 off（会误触发「跳过排序」分支）。
 */
class FavSortKeyTest {

    @Test
    fun distKeysSurvive() {
        assertEquals("dist:asc", FavStore.normalizeSortKey("dist:asc"))
        assertEquals("dist:desc", FavStore.normalizeSortKey("dist:desc"))
    }

    @Test
    fun stepKeysSurvive() {
        assertEquals("step:asc", FavStore.normalizeSortKey("step:asc"))
        assertEquals("step:desc", FavStore.normalizeSortKey("step:desc"))
    }

    @Test
    fun removedColumnsMigrateToDistDesc() {
        assertEquals("dist:desc", FavStore.normalizeSortKey("gain:asc"))
        assertEquals("dist:desc", FavStore.normalizeSortKey("gain:desc"))
        assertEquals("dist:desc", FavStore.normalizeSortKey("ratio:asc"))
        assertEquals("dist:desc", FavStore.normalizeSortKey("ratio:desc"))
    }

    @Test
    fun legacyOffStatesMigrateToDistDesc() {
        assertEquals("dist:desc", FavStore.normalizeSortKey("off"))
        assertEquals("dist:desc", FavStore.normalizeSortKey("dist:off"))
    }

    @Test
    fun bareDirectionsMapToDist() {
        assertEquals("dist:asc", FavStore.normalizeSortKey("asc"))
        assertEquals("dist:desc", FavStore.normalizeSortKey("desc"))
    }

    @Test
    fun garbageNeverYieldsOff() {
        assertEquals("dist:desc", FavStore.normalizeSortKey(null))
        assertEquals("dist:desc", FavStore.normalizeSortKey(""))
        assertEquals("dist:desc", FavStore.normalizeSortKey("whatever"))
        assertEquals("dist:desc", FavStore.normalizeSortKey("dist:xxx"))
        assertEquals("dist:desc", FavStore.normalizeSortKey("step:xxx"))
        assertEquals("dist:desc", FavStore.normalizeSortKey("gain"))
    }
}
