package cn.gridcalc.gridcalc

import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「跳过第一支撑」按品种独立（R4，规格 `_verify_shots/_sup_skip/spec-symbol.md` §6）。
 *
 * 纯 JVM：用 [FakePrefs] + `android.test.mock.MockContext` 覆盖持久化层，不依赖设备/网络。
 * 设备证据（重启保持、换品种同步、自选两行）另见 `_verify_shots/_sup_skip/implementation-symbol.md`。
 */
class SupSkipPerSymbolTest {

    // ── SharedPreferences 内存实现（Editor 合并写入，apply/commit 同效） ─────────────────────
    private class FakePrefs : SharedPreferences {
        val data = LinkedHashMap<String, Any?>()
        var editorCalls = 0
        var throwReads = false
        var throwWrites = false
        /** 2026-11-06 R5：仅 [getString] 抛（用于迁移 last 读异常的 select-throw 测试）。 */
        var throwGetString = false

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(key: String, defValue: String?): String? {
            if (throwReads || throwGetString) throw RuntimeException("read-string")
            return data[key] as? String ?: defValue
        }

        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? {
            if (throwReads) throw RuntimeException("read")
            @Suppress("UNCHECKED_CAST")
            return data[key] as? MutableSet<String> ?: defValues
        }

        override fun getInt(key: String, defValue: Int): Int {
            if (throwReads) throw RuntimeException("read")
            return data[key] as? Int ?: defValue
        }

        override fun getLong(key: String, defValue: Long): Long {
            if (throwReads) throw RuntimeException("read")
            return data[key] as? Long ?: defValue
        }

        override fun getFloat(key: String, defValue: Float): Float {
            if (throwReads) throw RuntimeException("read")
            return data[key] as? Float ?: defValue
        }

        override fun getBoolean(key: String, defValue: Boolean): Boolean {
            if (throwReads) throw RuntimeException("read")
            return data[key] as? Boolean ?: defValue
        }

        override fun contains(key: String): Boolean {
            if (throwReads) throw RuntimeException("read")
            return data.containsKey(key)
        }

        override fun edit(): SharedPreferences.Editor = Editor()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        private inner class Editor : SharedPreferences.Editor {
            private val ops = ArrayList<Pair<String, Any?>>()

            override fun putString(key: String, value: String?): SharedPreferences.Editor =
                apply0(key, value)

            override fun putStringSet(
                key: String, values: MutableSet<String>?
            ): SharedPreferences.Editor = apply0(key, values)

            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply0(key, value)
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply0(key, value)
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply0(key, value)
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor =
                apply0(key, value)

            override fun remove(key: String): SharedPreferences.Editor = apply0(key, null)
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
                if (throwWrites) throw RuntimeException("write")
                editorCalls++
                for ((k, v) in ops) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }

    private class FakeCtx(private val p: SharedPreferences) : android.content.ContextWrapper(null) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = p
        override fun getApplicationContext(): Context = this
    }

    private fun fresh(): Triple<FakePrefs, FakeCtx, SupSkip> {
        val p = FakePrefs()
        val c = FakeCtx(p)
        SupSkip.restore(c)
        return Triple(p, c, SupSkip)
    }

    @Test
    fun keyOfUsesCanonicalAliases() {
        // T7：唯一规范函数 canonicalSym（NG/NATGAS/NG=F→NG00Y；GC=F；000660）。
        assertEquals("mkt_skip_sup1_NG00Y", SupSkip.keyOf(" ng=f "))
        assertEquals(SupSkip.keyOf("NATGAS"), SupSkip.keyOf("ng"))
        assertEquals("mkt_skip_sup1_GC=F", SupSkip.keyOf("gc=f"))
        assertEquals("mkt_skip_sup1_000660", SupSkip.keyOf("000660"))
        assertEquals("", SupSkip.keyOf("   "))
    }

    @Test
    fun keySuffixOnlyWhenOn() {
        assertEquals("", SupSkip.keySuffix(false))
        assertEquals("|skip1", SupSkip.keySuffix(true))
    }

    @Test
    fun migrateTargetDecision() {
        // T4/T5：只有 legacy=true + last 非空 + 目标不存在 才迁移；其余只删旧键。
        assertTrue(SupSkip.migrateTarget(true, "NVDA", false))
        assertFalse(SupSkip.migrateTarget(true, "NVDA", true))
        assertFalse(SupSkip.migrateTarget(true, "", false))
        assertFalse(SupSkip.migrateTarget(false, "NVDA", false))
    }

    @Test
    fun perSymbolIndependentAndDefaultFalse() {
        // T1/T2/T6：A 开 B 关；拨 A 不影响 B；未知/空品种 false；空品种不落键。
        val (p, c, _) = fresh()
        val a = "ZZTEST_A"
        val b = "ZZTEST_B"
        assertFalse(SupSkip.current(a))
        assertFalse(SupSkip.current(b))
        SupSkip.set(c, a, true)
        assertTrue(SupSkip.current(a))
        assertFalse(SupSkip.current(b))
        assertTrue(p.data.containsKey(SupSkip.keyOf(a)))
        assertFalse(p.data.containsKey(SupSkip.keyOf(b)))
        SupSkip.set(c, a, false)
        assertFalse(SupSkip.current(a))
        assertFalse(SupSkip.current(b))
        SupSkip.set(c, "", true)
        assertFalse(p.data.keys.any { it.startsWith("mkt_skip_sup1_") && it.endsWith("_") })
    }

    @Test
    fun persistenceAcrossNewProcess() {
        // T3：set 后换新 Context（模拟重启）restore，各自保持。
        val p = FakePrefs()
        val c1 = FakeCtx(p)
        SupSkip.restore(c1)
        SupSkip.set(c1, "ZZTEST_P1", true)
        SupSkip.set(c1, "ZZTEST_P2", false)
        val c2 = FakeCtx(p)
        SupSkip.restore(c2)
        assertTrue(SupSkip.current("ZZTEST_P1"))
        assertFalse(SupSkip.current("ZZTEST_P2"))
    }

    @Test
    fun migrationMovesLegacyTrueToLastSymbolOnly() {
        // T4/T12：legacy=true + mkt_last_sym=A → 同一 Editor 写 A + 删 legacy；B 不产生 true。
        val p = FakePrefs()
        p.data["mkt_skip_sup1"] = true
        p.data["mkt_last_sym"] = "ZZTEST_MIG"
        p.editorCalls = 0
        SupSkip.restore(FakeCtx(p))
        assertTrue(SupSkip.current("ZZTEST_MIG"))
        assertFalse(SupSkip.current("ZZTEST_OTHER"))
        assertFalse("legacy 必须删除", p.data.containsKey("mkt_skip_sup1"))
        assertEquals("一次 restore 只开一个 Editor（put+remove 原子）", 1, p.editorCalls)
        // 幂等：再 restore 不应再写任何键（旧键已不存在，连空 Editor 都不开）。
        SupSkip.restore(FakeCtx(p))
        assertTrue(SupSkip.current("ZZTEST_MIG"))
        assertFalse(p.data.containsKey("mkt_skip_sup1"))
        assertEquals("第二次 restore 零写", 1, p.editorCalls)
    }

    @Test
    fun migrationDropsLegacyWithoutFanout() {
        // T5：legacy=false 或 last 空 → 全 false，只删 legacy，不产生任何 per-symbol true。
        val p = FakePrefs()
        p.data["mkt_skip_sup1"] = false
        SupSkip.restore(FakeCtx(p))
        assertTrue(p.data.keys.none { it.startsWith("mkt_skip_sup1_") })
        assertFalse(p.data.containsKey("mkt_skip_sup1"))

        val p2 = FakePrefs()
        p2.data["mkt_skip_sup1"] = true
        p2.data["mkt_last_sym"] = ""
        SupSkip.restore(FakeCtx(p2))
        assertTrue(p2.data.keys.none { it.startsWith("mkt_skip_sup1_") })
        assertFalse(p2.data.containsKey("mkt_skip_sup1"))
    }

    @Test
    fun migrationDoesNotOverwriteExistingTarget() {
        val p = FakePrefs()
        p.data["mkt_skip_sup1"] = true
        p.data["mkt_last_sym"] = "ZZTEST_EXIST"
        p.data[SupSkip.keyOf("ZZTEST_EXIST")] = false
        SupSkip.restore(FakeCtx(p))
        assertFalse("目标已有 false 时不得被 legacy true 覆盖", SupSkip.current("ZZTEST_EXIST"))
        assertFalse(p.data.containsKey("mkt_skip_sup1"))
    }

    @Test
    fun migrationSurvivesLastReadException() {
        // R4-M1：仅 getString 抛（getBoolean/contains 正常）→ last 按空串，仍删 legacy；
        // restore 不抛、不产生任何 per-symbol true、current(last) 为 false。
        val p = FakePrefs()
        p.data["mkt_skip_sup1"] = true
        p.data["mkt_last_sym"] = "ZZTEST_LAST"
        p.throwGetString = true
        SupSkip.restore(FakeCtx(p))  // 不得抛出
        assertFalse(SupSkip.current("ZZTEST_LAST"))
        assertFalse("legacy 必须删除", p.data.containsKey("mkt_skip_sup1"))
        assertTrue("不得产生 per-symbol true",
            p.data.keys.none { it.startsWith("mkt_skip_sup1_") && p.data[it] == true })
    }

    @Test
    fun readAndWriteFailuresDoNotCrash() {
        // T13：读异常 false；写异常不抛（不回滚 UI 的既有取舍）。
        val p = FakePrefs()
        val c = FakeCtx(p)
        SupSkip.restore(c)
        p.throwReads = true
        assertFalse(SupSkip.current("ZZTEST_READ"))
        p.throwReads = false
        p.throwWrites = true
        SupSkip.set(c, "ZZTEST_WRITE", true)
        p.throwWrites = false
        assertFalse("写失败后不留下内存真值", SupSkip.current("ZZTEST_WRITE"))
    }

    @Test
    fun perSymbolKeyDiffersOnlyBySymbol() {
        // T8 键层：A/B 键不同；开态后缀只加在末尾（FavDist 键由 FavDistKeyTest 钉死）。
        val a = SupSkip.keyOf("ZZTEST_K1")
        val b = SupSkip.keyOf("ZZTEST_K2")
        assertTrue(a != b)
        assertEquals("|skip1", SupSkip.keySuffix(true))
        assertEquals("", SupSkip.keySuffix(false))
    }
}
