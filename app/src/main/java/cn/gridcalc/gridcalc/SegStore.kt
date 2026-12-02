package cn.gridcalc.gridcalc

import android.content.SharedPreferences

/**
 * 分段吸筹按品种持久化：每品种一组键（后缀 = [MktData.canonicalSym]），读键即真源、不缓存第二份。
 *
 * 未绑定品种时后缀为空、落 `seg_hi_` 空桶，不拿别的品种顶替；旧全局键只做一次性迁移（[migrateLegacy]）。
 */
object SegStore {
    /** 与 `MainActivity.prefs()` 同一个文件。 */
    const val PREF_FILE = "gridcalc"

    /** 输入键前缀；后接 [MktData.canonicalSym]。 */
    const val PREF_PREFIX = "seg_"

    /** 结果快照键前缀；后接 [MktData.canonicalSym]。 */
    const val SNAP_PREFIX = "seg_snap_"

    /** 五格输入的字段名 = 键后缀，顺序固定：上限 / 下限 / 笔数 / 规模 / 杠杆。 */
    val FIELDS: List<String> = listOf("hi", "lo", "n", "total", "lev")

    /** 分配方式的字段名（值存 [SegMode] 的 name）。 */
    const val FIELD_MODE = "mode"

    /** 生成方向（存 [SegSide] 的 name；旧存档缺省做多）。 */
    const val FIELD_SIDE = "side"

    val ALL_FIELDS: List<String> = FIELDS + FIELD_MODE + FIELD_SIDE

    /** 旧全局快照键，仅 [migrateLegacy] 读一次。 */
    private const val LEGACY_SNAP = "seg_snap"

    /** 已退役的手填保证金键：迁移时清掉，不再写。 */
    private const val LEGACY_MARGIN = "margin"

    /** 迁移的品种来源，与 `MktPanel.persistLastSym` 同口径。 */
    private const val PREF_LAST_SYM = "mkt_last_sym"

    fun symOf(sym: String): String = MktData.canonicalSym(sym)

    /** 某品种某字段的键。`sym` 为空 ⟹ 空桶（`seg_hi_`），与旧全局键 `seg_hi` 不撞。 */
    fun key(field: String, sym: String): String = PREF_PREFIX + field + "_" + symOf(sym)

    fun snapKey(sym: String): String = SNAP_PREFIX + symOf(sym)

    private fun legacyKey(field: String): String = PREF_PREFIX + field

    /** 读某品种的全部字段；没存过的字段不出现在 map 里（调用方据此保留 XML 默认或留空）。 */
    fun load(p: SharedPreferences, sym: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (f in ALL_FIELDS) p.getString(key(f, sym), null)?.let { out[f] = it }
        return out
    }

    /** 写某品种的全部字段，一次提交；值为 null 的字段写空串，不留上一版的旧值。 */
    fun save(p: SharedPreferences, sym: String, values: Map<String, String>) {
        val e = p.edit()
        for (f in ALL_FIELDS) e.putString(key(f, sym), values[f] ?: "")
        e.remove(key(LEGACY_MARGIN, sym))
        e.apply()
    }

    /** 读某品种的结果快照（原样 JSON 串；解析归 MainActivity）。 */
    fun loadSnap(p: SharedPreferences, sym: String): String? = p.getString(snapKey(sym), null)

    fun saveSnap(p: SharedPreferences, sym: String, json: String) {
        p.edit().putString(snapKey(sym), json).apply()
    }

    /**
     * 旧全局键一次性迁到 `mkt_last_sym` 名下：目标桶缺该字段才写，写与删同在一个 Editor 提交。
     */
    fun migrateLegacy(p: SharedPreferences): Boolean {
        val sym = symOf(p.getString(PREF_LAST_SYM, "") ?: "")
        val e = p.edit()
        var moved = false
        for (f in ALL_FIELDS) {
            val k = key(f, sym)
            if (p.contains(k)) continue          // 目标桶已有存档 ⟹ 不覆盖
            val v = p.getString(legacyKey(f), null) ?: continue
            e.putString(k, v)
            e.remove(legacyKey(f))
            moved = true
        }
        if (p.contains(legacyKey(LEGACY_MARGIN))) {
            e.remove(legacyKey(LEGACY_MARGIN))
            moved = true
        }
        if (!p.contains(snapKey(sym))) {
            val v = p.getString(LEGACY_SNAP, null)
            if (v != null) {
                e.putString(snapKey(sym), v)
                e.remove(LEGACY_SNAP)
                moved = true
            }
        }
        if (moved) e.apply()
        return moved
    }
}
