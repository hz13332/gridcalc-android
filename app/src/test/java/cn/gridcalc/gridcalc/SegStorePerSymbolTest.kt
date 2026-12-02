package cn.gridcalc.gridcalc

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 分段吸筹按品种独立：一个品种一份键，B 存不许顶掉 A。 */
class SegStorePerSymbolTest {

    /** SharedPreferences 内存实现（Editor 合并写入，apply/commit 同效）。 */
    private class FakePrefs : SharedPreferences {
        val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(key: String, defValue: String?): String? = data[key] as? String ?: defValue

        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return data[key] as? MutableSet<String> ?: defValues
        }

        override fun getInt(key: String, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = Editor()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val ops = ArrayList<Pair<String, Any?>>()

            override fun putString(key: String, value: String?) = apply0(key, value)
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply0(key, values)
            override fun putInt(key: String, value: Int) = apply0(key, value)
            override fun putLong(key: String, value: Long) = apply0(key, value)
            override fun putFloat(key: String, value: Float) = apply0(key, value)
            override fun putBoolean(key: String, value: Boolean) = apply0(key, value)
            override fun remove(key: String) = apply0(key, null)

            override fun clear(): SharedPreferences.Editor {
                ops.clear()
                data.clear()
                return this
            }

            override fun commit(): Boolean {
                flush()
                return true
            }

            override fun apply() = flush()

            private fun apply0(key: String, value: Any?): SharedPreferences.Editor {
                ops.add(key to value)
                return this
            }

            private fun flush() {
                for ((k, v) in ops) if (v == null) data.remove(k) else data[k] = v
            }
        }
    }

    private fun state(hi: String, lo: String, n: String, mode: String = "LADDER"): Map<String, String> =
        mapOf("hi" to hi, "lo" to lo, "n" to n, "total" to "1000", "lev" to "10",
            SegStore.FIELD_MODE to mode, SegStore.FIELD_SIDE to "LONG")

    private fun fresh() = FakePrefs()

    @Test
    fun saveTwicePerSymbol_keepsBoth() {
        val p = fresh()
        SegStore.save(p, "AAPL", state("250", "200", "5"))
        SegStore.save(p, "NVDA", state("180", "150", "8"))

        assertEquals(state("250", "200", "5"), SegStore.load(p, "AAPL"))
        assertEquals(state("180", "150", "8"), SegStore.load(p, "NVDA"))
    }

    /** ② 旧全局键名一个都不许再被写（`seg_hi` 必须始终不存在）。 */
    @Test
    fun keysCarrySymbol_neverLegacyName() {
        val p = fresh()
        SegStore.save(p, "AAPL", state("250", "200", "5"))

        assertTrue(p.contains("seg_hi_AAPL"))
        assertTrue(p.contains("seg_mode_AAPL"))
        assertFalse(p.contains("seg_hi"))
        assertFalse(p.contains("seg_mode"))
    }

    @Test
    fun symbolIsCanonicalized() {
        val p = fresh()
        SegStore.save(p, " aapl ", state("250", "200", "5"))

        assertEquals(state("250", "200", "5"), SegStore.load(p, "AAPL"))
        assertEquals("seg_hi_AAPL", SegStore.key("hi", "aapl"))
    }

    @Test
    fun noSymbolBucketIsSeparate() {
        val p = fresh()
        SegStore.save(p, "AAPL", state("250", "200", "5"))
        SegStore.save(p, "", state("1", "2", "3"))

        assertEquals(state("250", "200", "5"), SegStore.load(p, "AAPL"))
        assertEquals("1", SegStore.load(p, "")["hi"])
        assertTrue(p.contains("seg_hi_"))
    }

    @Test
    fun snapshotPerSymbol() {
        val p = fresh()
        SegStore.saveSnap(p, "AAPL", "{\"a\":1}")
        SegStore.saveSnap(p, "NVDA", "{\"a\":2}")

        assertEquals("{\"a\":1}", SegStore.loadSnap(p, "AAPL"))
        assertEquals("{\"a\":2}", SegStore.loadSnap(p, "NVDA"))
        assertNull(SegStore.loadSnap(p, "TSLA"))
    }

    @Test
    fun migrateLegacy_movesToLastSymAndRemovesGlobals() {
        val p = fresh()
        p.edit().putString("seg_hi", "250").putString("seg_lo", "200").putString("seg_n", "5")
            .putString("seg_total", "1000").putString("seg_lev", "10").putString("seg_margin", "")
            .putString("seg_mode", "FIXED").putString("seg_snap", "{}")
            .putString("mkt_last_sym", "nvda").apply()

        assertTrue(SegStore.migrateLegacy(p))

        // 旧迁移只搬旧键，不造新 side 键；调用方读不到时按 LONG（见 MainActivity）
        assertEquals(state("250", "200", "5", "FIXED") - SegStore.FIELD_SIDE, SegStore.load(p, "NVDA"))
        assertEquals("{}", SegStore.loadSnap(p, "NVDA"))
        assertFalse(p.contains("seg_hi"))
        assertFalse(p.contains("seg_mode"))
        assertFalse(p.contains("seg_snap"))
        assertFalse(p.contains("seg_margin"))
        // 幂等：第二次没有旧键可迁
        assertFalse(SegStore.migrateLegacy(p))
    }

    /** ⑦ 目标品种已经有存档 ⟹ 绝不拿旧全局值盖回去。 */
    @Test
    fun migrateLegacy_neverOverwritesExisting() {
        val p = fresh()
        p.edit().putString("seg_hi", "250").putString("mkt_last_sym", "AAPL").apply()
        SegStore.save(p, "AAPL", state("111", "222", "3"))

        assertFalse(SegStore.migrateLegacy(p))
        assertEquals("111", SegStore.load(p, "AAPL")["hi"])
    }

    @Test
    fun migrateLegacy_noLegacy_noWrite() {
        val p = fresh()
        assertFalse(SegStore.migrateLegacy(p))
        assertTrue(p.data.isEmpty())
    }

    @Test
    fun sidePerSymbol_keepsBoth() {
        val p = fresh()
        SegStore.save(p, "AAPL", state("250", "200", "5") + (SegStore.FIELD_SIDE to "LONG"))
        SegStore.save(p, "NVDA", state("180", "150", "8") + (SegStore.FIELD_SIDE to "SHORT"))

        assertEquals("LONG", SegStore.load(p, "AAPL")[SegStore.FIELD_SIDE])
        assertEquals("SHORT", SegStore.load(p, "NVDA")[SegStore.FIELD_SIDE])
    }

    @Test
    fun sideDefaultsToLongForOldRecords() {
        val p = fresh()
        fun oldState() = mapOf("hi" to "250", "lo" to "200", "n" to "5", "total" to "1000",
            "lev" to "10", SegStore.FIELD_MODE to "LADDER")
        SegStore.save(p, "AAPL", oldState())   // 旧版没有 side 键
        // save() 对缺字段写空串；调用方把空串当 LONG（MainActivity.side 的 ?: LONG）
        assertEquals("", SegStore.load(p, "AAPL")[SegStore.FIELD_SIDE])
    }
}
