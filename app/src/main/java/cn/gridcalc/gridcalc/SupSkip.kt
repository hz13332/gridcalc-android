package cn.gridcalc.gridcalc

import android.content.Context
import android.content.SharedPreferences

/**
 * 「跳过第一支撑」—— **唯一所有者**（选择规则 + 按品种持久化，2026-11-06 用户裁定「按品种独立」）。
 *
 * 用户口径：周期切换行下方独立一行的两态开关；开启后忽略「现价下方最近一条支撑」，
 * 改用原第二/第三支撑作为新的第一/第二支撑；默认关、**按品种**持久化（A 开不影响 B）。
 *
 * 符号与公式（规格 `_verify_shots/_sup_skip/spec.md` §2.2，逐字实现）：
 *  - S = `Profile.sup`，顺序**高价 → 低价**（MktData 腰斩扫描的生产顺序，不变、不排序）；
 *  - P = 现价 = 绘制列表最后一根收盘 `ks.last().c`；
 *  - B = `[p ∈ S | p < P]`（**严格小于**，保持 S 原顺序 ⟹ `B[0]` 是现价下方最近的一条）；
 *  - F_off = `B.take(2)`；F_on = `B.drop(1).take(2)`；F = 开关 ? F_on : F_off。
 *
 * 三条硬规则（规格 §2.2）：
 *  1. 跳过的是「现价下方第一条」，不是全局扫出的第一行；现价上方的支撑本来就不在 B 里；
 *  2. 现价之上的支撑**永不显示**（线/数值/高亮/联动/自选全都不显示）；
 *  3. `|F| = min(2, |B| - (开 ? 1 : 0))`，不足即隐藏对应线/行。
 *
 * ⚠⚠ 唯一性判据（规格 §2.4，评审可直接 grep）：
 *  - `Profile.sup` 的 `< cur` 过滤只允许出现在 [below]；
 *  - `drop(1)` 只允许出现在 [shown] / [shownPairs]；
 *  - `MktView` / `FavDist` / `MktPanel` / `app/src/test` 中不得再写第二份
 *    `filter { it < cur }` / `drop(1)` / `take(2)` 组合。
 *
 * ⚠ 本类不读时间/网络/View；开关值不经 SharedPreferences 进绘制层（由 MktPanel 经
 *   chart.skipFirstSup 单一入参传入，保证 Paparazzi/单测纯 JVM 运行）；
 *   MktView.onFill() 读 theme 的既有口径保留。
 *
 * ⚠⚠ 2026-11-06（R4）：持久化从「一个全局 Boolean」改为**每品种一个 Boolean 键**。
 *   真源 = `SharedPreferences("gridcalc")` 的 `mkt_skip_sup1_<canonicalSym>`；
 *   [current] 每次直接读键（不缓存第二份），`@Volatile app` 只保存 Application Context。
 *   旧全局键 [PREF_KEY_LEGACY] 只在 [restore] 迁移时读一次，**只迁 `mkt_last_sym` 那一个**
 *   （绝不铺全量），迁移后删除；迁移与目标写入在**同一个 Editor** 内提交（原子）。
 */
object SupSkip {
    /** 与既有设置同介质（`MainActivity.kt` 的 `prefs()` 同一个文件）。 */
    const val PREF_FILE = "gridcalc"

    /** 每品种键前缀；后接 [MktData.canonicalSym] 的结果。 */
    const val PREF_PREFIX = "mkt_skip_sup1_"

    /**
     * 旧全局键（R1–R3 使用）。2026-11-06 起**仅迁移读**；[restore] 后必须不存在。
     * 不再提供任何「写全局键」的 API —— 生产路径不许可全局开关。
     */
    const val PREF_KEY_LEGACY = "mkt_skip_sup1"

    /** 旧全局键迁移时的品种来源（`MktPanel.persistLastSym` 写入口径）。 */
    private const val PREF_LAST_SYM = "mkt_last_sym"

    /** 自选距离缓存键的模式后缀：**只在开启时追加**，关态键逐字不变（`MktDataAliasTest` 钉着）。 */
    const val KEY_SUFFIX = "|skip1"

    /**
     * 应用级 Context（只用于读 SharedPreferences；弱生命周期由 Application 保证）。
     * `@Volatile`：[restore] 在 UI/启动线程写，[current] 可能被自选后台线程读。
     */
    @Volatile
    private var app: Context? = null

    /**
     * 冷启动恢复：`MainActivity.onCreate` 在 `setContentView` **之前**调用。
     *
     * 只做两件事：① 绑定 Application Context；② 执行一次旧全局键迁移（§2.4）。
     * 迁移异常吞掉，不崩溃、不删旧键（下次启动再试）。
     */
    fun restore(ctx: Context) {
        val a = ctx.applicationContext ?: ctx
        app = a
        try {
            migrate(a.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE))
        } catch (_: Throwable) {
            // 读失败/迁移失败：不删旧键、不写目标；后续 current() 读不到就回落 false。
        }
    }

    /**
     * **唯一键入口**：`mkt_skip_sup1_<MktData.canonicalSym(sym)>`。
     *
     * - 规范化只允许 [MktData.canonicalSym]（NG/NATGAS/NG=F→NG00Y、GC=F、000660 同键）；
     * - 空串/纯空白 → `""`（[current] 不读、[set] 不写，默认 false）；
     * - **禁止**用 `MktData.fetchKeyOf`：那会让 XAUUSD 与 GC=F 共用状态，而
     *   `mkt_last_sym`/自选键仍按 canonicalSym，迁移与缓存会错位。
     */
    fun keyOf(sym: String): String {
        val c = MktData.canonicalSym(sym)
        return if (c.isEmpty()) "" else PREF_PREFIX + c
    }

    /**
     * 该品种当前是否开启。缺键/读异常/空品种/尚未 [restore] 一律 false。
     *
     * ⚠ 每次直接读 SharedPreferences（不在进程内缓存第二份）：UI 线程拨动与自选
     *   后台线程读取之间不存在「镜像不同步」窗口；SP 单键读取是线程安全的。
     */
    fun current(sym: String): Boolean {
        val a = app ?: return false
        val key = keyOf(sym)
        if (key.isEmpty()) return false
        return try {
            a.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).getBoolean(key, false)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 只写**该品种**的键（UI 拨动 / 迁移之外唯一写入口）。
     *
     * 空品种直接返回；写盘失败**不回滚**屏上状态（存储问题不该让开关跳回去），
     * 下次启动回落默认关。`apply()` 在内存中同步更新，随后的 [current] 能读到新值。
     */
    fun set(ctx: Context, sym: String, v: Boolean) {
        val key = keyOf(sym)
        if (key.isEmpty()) return
        val a = ctx.applicationContext ?: ctx
        try {
            a.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
                .edit().putBoolean(key, v).apply()
        } catch (_: Throwable) {
            // 写盘失败吞掉：与 R1–R3 的取舍一致（屏上状态由 View 承担）。
        }
    }

    /** 自选距离缓存键的模式后缀；关态返回空串 ⟹ 键逐字等于改动前。无默认参（必须显式传）。 */
    fun keySuffix(skip: Boolean): String = if (skip) KEY_SUFFIX else ""

    /**
     * 迁移判定（**纯函数**，单测覆盖）：true = 把旧全局 true 写到 target。
     *
     * 只有「legacy=true 且目标品种非空且目标键不存在」才迁移；其余（legacy false /
     * last 空 / 目标已有值）一律只删 legacy。**绝不铺全量**。
     */
    internal fun migrateTarget(legacy: Boolean, lastSym: String, targetExists: Boolean): Boolean =
        legacy && lastSym.isNotEmpty() && !targetExists

    /**
     * 旧全局键迁移（`restore` 内一次）。
     *
     * 顺序严格按 spec §2.4：读 legacy → 读 last（canonical）→ target 是否存在 →
     * **同一个 Editor** `put(target,true).remove(legacy).apply()`（或只 remove）。
     *
     * ⚠ 读异常边界（2026-11-06 R5 / R4-M1）：`getString(mkt_last_sym)` 的异常**局部兜底为空串**，
     *   然后继续 `remove(legacy)`（不得产生任何 per-symbol true）；legacy 本身的读异常仍冒到
     *   [restore] 外层 catch 并中止（不删旧键，下次再试）。
     */
    private fun migrate(sp: SharedPreferences) {
        // 键不存在 = 已迁移过/从未写过：直接返回，连一次空 Editor 都不开（幂等且零写）。
        if (!sp.contains(PREF_KEY_LEGACY)) return
        val legacy = sp.getBoolean(PREF_KEY_LEGACY, false)
        // spec-symbol.md §2.4：last 读异常按空串处理，再继续删 legacy —— 不能把异常冒到
        // restore 外层，否则 legacy 会永久残留（t24 R4-M1）。
        val lastRaw = try {
            sp.getString(PREF_LAST_SYM, "")
        } catch (_: Throwable) {
            ""
        }
        val last = MktData.canonicalSym(lastRaw ?: "")
        val target = keyOf(last)
        // 空 target 视为「已存在/不可写」，migrateTarget 会返回 false（只删 legacy）。
        val exists = if (target.isEmpty()) true else sp.contains(target)
        val ed = sp.edit()
        if (migrateTarget(legacy, last, exists)) ed.putBoolean(target, true)
        ed.remove(PREF_KEY_LEGACY).apply()
    }

    /**
     * B：现价下方的支撑，**保持 S 的高价→低价顺序**（不排序）。
     * 谓词必须**严格小于**：支撑等于现价不算「下方」，否则会画出一条压在现价上的线。
     */
    fun below(sup: List<Double>, cur: Double): List<Double> = sup.filter { it < cur }

    /** F：屏上显示序列（≤2）。关 = `B.take(2)`；开 = `B.drop(1).take(2)`。skip 必须显式传。 */
    fun shown(sup: List<Double>, cur: Double, skip: Boolean): List<Double> {
        val b = below(sup, cur)
        return (if (skip) b.drop(1) else b).take(2)
    }

    /**
     * 带档位号的同一规则（`MktView` 的高亮柱与支撑线必须同源）。
     * `Profile.supIdx` 与 `Profile.sup` 等长；索引不齐时档位记 `-1`
     * （`MktView` 侧再用 `it in 0 until rows` 过滤，`-1` 自然不会高亮）。
     */
    fun shownPairs(
        sup: List<Double>, idx: List<Int>, cur: Double, skip: Boolean
    ): List<Pair<Double, Int>> {
        val pairs = if (idx.size == sup.size) sup.zip(idx) else sup.map { it to -1 }
        val b = pairs.filter { it.first < cur }
        return (if (skip) b.drop(1) else b).take(2)
    }

    /**
     * 空态归因（**唯一判据**，规格 §7.2）：
     *  - `NONE`：有可显示值；
     *  - `SKIPPED`：**开** 且 `|B| == 1`（显示值被自己跳过后掏空）；
     *  - `MISS`：其余（数据已到但腰斩法未命中；`|B| == 0` 永远是 MISS，不是 SKIPPED）。
     *
     * ⚠ `|B| >= 2` 时开态至少还剩 1 条，不可能走到空态；若真传入（如显示的
     *   `supShow` 为空但 `belowCount >= 2`，属上游 bug），归因仍是 MISS ——
     *   绝不把上游不同源说成「被跳过」，规格 §12.2 的 `emptyState(0,2,true)=MISS` 即此。
     */
    enum class Empty { NONE, MISS, SKIPPED }

    fun emptyState(shownSize: Int, belowCount: Int, skip: Boolean): Empty = when {
        shownSize > 0 -> Empty.NONE
        skip && belowCount == 1 -> Empty.SKIPPED
        else -> Empty.MISS
    }
}
