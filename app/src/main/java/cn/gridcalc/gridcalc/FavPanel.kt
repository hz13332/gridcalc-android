package cn.gridcalc.gridcalc

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

// ---------- 自选收藏 · 存储层 ----------

data class FavItem(val s: String, val t: String)

private data class RowMeta(val gain: Double?)

object FavStore {
    private const val PF = "gridcalc_fav"
    private const val KEY = "gc_fav"
    private const val SORTKEY = "gc_favsort"

    /** 屏显符号走 canonicalSym：A股交易所前缀可见，港股宽度不补零。 */
    fun displaySym(s: String): String = MktData.canonicalSym(s)

    /** 类型按现役 symType 重算（唯一真源）：A/H 旧值与空值归一，其余原样保留。 */
    private fun normType(canonical: String, t: String): String {
        if (t == "hk" || t == "ashare") return MktData.symType(canonical)
        if (t.isEmpty()) return MktData.symType(canonical)
        return t
    }

    fun tag(t: String): String = when (t) {
        "hk" -> "港股"
        "ashare" -> "A股"
        "crypto" -> "币"
        // 徽章用词「贵金」，不是「贵金属」。
        "gold" -> "贵金"
        "silver" -> "贵金"
        "stock" -> "美股"
        "cmdty" -> "商品"
        "kr" -> "韩股"
        "unsupported" -> "不支持"
        else -> t
    }

    private fun prefs(c: Context) =
        c.getSharedPreferences(PF, Context.MODE_PRIVATE)

    /** 落盘记录归一一次；规范符号优先于别名（NG 别名让位）。 */
    internal fun canonicalItems(items: List<FavItem>): List<FavItem> {
        val preferred = LinkedHashMap<String, FavItem>()
        for (item in items) {
            val raw = item.s.trim()
            val canonical = MktData.canonicalSym(raw)
            if (raw == canonical) preferred.putIfAbsent(
                canonical, FavItem(canonical, normType(canonical, item.t)))
        }
        val seen = HashSet<String>()
        val out = ArrayList<FavItem>(items.size)
        for (item in items) {
            val canonical = MktData.canonicalSym(item.s)
            if (canonical.isEmpty() || !seen.add(canonical)) continue
            out.add(preferred[canonical] ?: FavItem(canonical, normType(canonical, item.t)))
        }
        return out
    }

    private fun readRaw(c: Context): MutableList<FavItem> {
        val out = mutableListOf<FavItem>()
        try {
            val a = JSONArray(prefs(c).getString(KEY, "[]") ?: "[]")
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val s = o.optString("s", "")
                if (s.isNotEmpty()) out.add(FavItem(s, o.optString("t", "")))
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun get(c: Context): MutableList<FavItem> {
        val raw = readRaw(c)
        val normalized = canonicalItems(raw)
        if (normalized != raw) set(c, normalized)
        return normalized.toMutableList()
    }

    // 写 SP 全程 try/catch：失败降级为「仅本次会话生效」，不崩。
    private fun set(c: Context, a: List<FavItem>) {
        try {
            val j = JSONArray()
            for (it in canonicalItems(a)) {
                j.put(JSONObject().put("s", it.s).put("t", it.t))
            }
            prefs(c).edit().putString(KEY, j.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun isFav(c: Context, s: String): Boolean {
        val canonical = MktData.canonicalSym(s)
        return canonical.isNotEmpty() && get(c).any { it.s == canonical }
    }

    fun add(c: Context, s: String, t: String) {
        val canonical = MktData.canonicalSym(s)
        if (canonical.isEmpty()) return
        val a = get(c)
        if (a.none { it.s == canonical }) {
            a.add(FavItem(canonical, t.ifEmpty { MktData.symType(canonical) }))
            set(c, a)
        }
    }

    fun remove(c: Context, s: String) {
        val canonical = MktData.canonicalSym(s)
        set(c, get(c).filter { it.s != canonical })
    }

    // 排序两键互斥 dist|step × asc|desc；任何出口都不返回 off，否则「跳过排序」分支会被坏值误触发。
    fun getSort(c: Context): String {
        val raw = try {
            prefs(c).getString(SORTKEY, "dist:desc")
        } catch (_: Exception) {
            null
        }
        return normalizeSortKey(raw)
    }

    /** 排序键规范化（纯函数，可单测）：旧 gain:/ratio:/off 与任何坏值一律落 dist:desc。 */
    internal fun normalizeSortKey(raw: String?): String {
        val v = raw ?: "off"
        if (v.contains(':')) {
            val p = v.split(":")
            if (p.size == 2 &&
                (p[0] == "dist" || p[0] == "step" || p[0] == "gain" || p[0] == "ratio") &&
                (p[1] == "asc" || p[1] == "desc")
            ) return if (p[0] == "dist" || p[0] == "step") v else "dist:desc"
            return "dist:desc"
        }
        return when (v) {
            "asc" -> "dist:asc"
            "desc" -> "dist:desc"
            else -> "dist:desc"
        }
    }

    fun setSort(c: Context, v: String) {
        try { // v4 D10:写失败降级为内存态,不崩
            prefs(c).edit().putString(SORTKEY, v).apply()
        } catch (_: Exception) {
        }
    }
}

// ---------- 自选页 · 面板接线 ----------
// 点行直达行情页；长按行根展开行内确认条。勿加回侧滑与长按 600ms 两套手势。
// 搜索排序：精确 > 前缀 > 包含；候选剔除已收藏、上限 12。

/**
 * 统一轮（app 唯一的出网轮次）的一个取数目标：品种 + 周期 + 根数；asRow=true 时还要在自选页画一行。
 * 行情页与自选行都只是它的消费方，谁都不许自己再开一口。
 */
data class MktTarget(val sym: String, val tf: String, val n: Int, val asRow: Boolean)

class FavPanel(
    private val act: MainActivity,
    page: View,
    private val mkt: MktPanel,
    /** 回调 (代码, 显示名)：显示名取 MktSuggest.favName(sym)，不是 FavItem.t（t 是市场标签）。 */
    private val onPick: (String, String) -> Unit
) {

    private val searchInp: EditText = page.findViewById(R.id.fav_search)
    // 容器用 LinearLayout：ScrollView 里的 RecyclerView 只量出一屏。点击靠行根监听，与容器无关。
    private val favList: LinearLayout = page.findViewById(R.id.fav_list)

    /** t131 四态当前值，切换后据此重绘一次。 */
    @Volatile private var t131State: String = "ok"
    private val favEmptyV: View? = page.findViewById(R.id.fav_empty)
    private val favSkelV: View? = page.findViewById(R.id.fav_skel)
    private val favErrHeadV: View? = page.findViewById(R.id.fav_errhead)
    private val favStateLineV: View? = page.findViewById(R.id.fav_stateline)
    // 屏底「距支撑 实时 N / 无源 N」计数行。
    private val favCountV: android.widget.TextView? = page.findViewById(R.id.fav_count)

    // 列头：透明底 + 底边 1dp colorBorder（fav_row_line 给）、elevation 0；勿改回 headBg()/elev_row。

    private val favSrcRowV: View? = page.findViewById(R.id.fav_srcrow)
    // 列头用 LinearLayout：逐腿明细每腿一行。
    private val favSrcDetailV: android.widget.LinearLayout? = page.findViewById(R.id.fav_srcdetail)
    // 现役列头：距支撑 + 步长阈值（收益率/距离比已退役）。
    private val sortDist: Button = page.findViewById(R.id.fav_sort_dist)
    private val sortStep: Button = page.findViewById(R.id.fav_sort_step)

    init {
        MktSuggest.attach(act)
        // 持久化层用 applicationContext：首帧 repaint 就能读到上次成功值。
        FavDist.attach(act)
    }

    // 搜索候选用内联容器（同窗口、不抢焦点、不收起键盘）；内容超 248dp 内部滚动。
    private val sugBox: LinearLayout = page.findViewById(R.id.fav_sug_box)
    // 候选层内边距归零，横向内缩由 sugRow 的 space_3 承担，否则与行内边距双重内缩。
    private val resultsBox: LinearLayout = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, 0)
    }
    // 内滚：内容真超 248dp（canScrollVertically）时，在 dispatchTouchEvent 里对父链
    // requestDisallowInterceptTouchEvent(true)，UP/CANCEL 还回去 —— 同向外层 ScrollView 会把 MOVE 全抢走。
    // 不能用 onTouchEvent：候选行 clickable 会吃掉 DOWN。
    private val sugScroll: ScrollView = object : ScrollView(act) {
        override fun dispatchTouchEvent(e: MotionEvent): Boolean {
            val handled = super.dispatchTouchEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> if (canScrollVertically(1) || canScrollVertically(-1)) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    parent?.requestDisallowInterceptTouchEvent(false)
            }
            return handled
        }
    }.apply {
        isVerticalScrollBarEnabled = false
        addView(resultsBox)
    }

    /** 候选层内宽 = 父容器内容宽 − margin − padding（首次展示时本层 GONE 也算得对）：候选层离屏边 16dp、
     *  输入框 20dp，拿输入框宽会让 sugScroll 窄 8dp；父容器未布局才回落 searchInp.width。 */
    private fun sugInnerWidth(): Int {
        val parent = sugBox.parent as? View ?: return searchInp.width
        var w = parent.width - parent.paddingLeft - parent.paddingRight
        val lp = sugBox.layoutParams as? ViewGroup.MarginLayoutParams
        if (lp != null) w -= lp.leftMargin + lp.rightMargin
        w -= sugBox.paddingLeft + sugBox.paddingRight
        return if (w > 0) w else searchInp.width
    }

    private val handler = Handler(Looper.getMainLooper())
    private var fsRunnable: Runnable? = null
    private var fsGen = 0

    private data class FavRow(
        val it: FavItem,
        var d: DistR?,
        val m: RowMeta
    )

    // 行壳建一次挂进 favList，用「符号→行壳」表逐条更新；点击挂法与不重建语义不变。
    private val shells = mutableMapOf<String, RowShell>()
    private var rowData: List<FavRow> = emptyList()
    /** 当前展开确认条的品种；null = 都没展开。同时只展开一行。 */
    private var confirmSym: String? = null

    /** 切换确认条：只重绑新旧两行。 */
    private fun setConfirm(s: String?) {
        if (confirmSym == s) return
        val old = confirmSym
        confirmSym = s
        old?.let { o -> shells[o]?.let { sh -> rowData.find { it.it.s == o }?.let { r ->
            bindRowShell(sh, r, pendingSyms.contains(o), false) } } }
        s?.let { n -> shells[n]?.let { sh -> rowData.find { it.it.s == n }?.let { r ->
            bindRowShell(sh, r, pendingSyms.contains(n), true) } } }
    }

    /** 换数据：行壳按品种复用，只做「增 / 删 / 换序 + 重绑文本」。
     *  整表拆了重建会掉帧，按下到抬起之间换掉 View 还会吞掉点击。 */
    private fun submitRows(newRows: List<FavRow>) {
        rowData = newRows
        if (confirmSym != null && rowData.none { it.it.s == confirmSym }) confirmSym = null
        val next = LinkedHashMap<String, RowShell>()
        for (r in newRows) {
            val sh = shells[r.it.s] ?: createRowShell().also { s ->
                s.root.setOnClickListener {
                    val sym = s.boundSym ?: return@setOnClickListener
                    hideResults()
                    onPick(sym, MktSuggest.favName(sym))
                }
                s.root.setOnLongClickListener {
                    val sym = s.boundSym ?: return@setOnLongClickListener false
                    setConfirm(sym)
                    true
                }
            }
            next[r.it.s] = sh
        }
        // ① 品种已移出自选 → 摘掉那一行
        for ((sym, sh) in shells) if (!next.containsKey(sym)) favList.removeView(sh.root)
        // ② 顺序真变了才动子 View 顺序（重排会 detach，尽量少做）
        val wantOrder = newRows.map { it.it.s }
        val curOrder = (0 until favList.childCount).map { favList.getChildAt(it) }
        val sameOrder = curOrder.size == wantOrder.size &&
            wantOrder.indices.all { i -> next[wantOrder[i]]?.root === curOrder[i] }
        if (!sameOrder) {
            for (r in newRows) next[r.it.s]?.root?.let { favList.removeView(it) }
            for (r in newRows) next[r.it.s]?.root?.let { favList.addView(it) }
        }
        // ③ 重绑每行（值、名字、距支撑、确认条、末行发丝线）
        for ((idx, r) in newRows.withIndex()) {
            val sh = next[r.it.s] ?: continue
            // 行底边：透明底 + 底边 1dp colorBorder（fav_row_line），末行不画线；勿改回 sliceBg/elev_row/outline。
            if (idx == newRows.lastIndex) sh.root.background = null
            else sh.root.setBackgroundResource(R.drawable.fav_row_line)
            bindRowShell(sh, r, pendingSyms.contains(r.it.s), confirmSym == r.it.s)
        }
        shells.clear()
        shells.putAll(next)
    }


    /** 字号不动、只调字距；字距仍不够时按 measureText 量出的宽度做确定性横向压缩（textScaleX，不是字号）。 */
    private fun fitTextScale(tv: TextView, avail: Int) {
        val t = tv.text?.toString().orEmpty()
        if (t.isEmpty()) return
        // 字距三档：短值 -0.02em / 8 字 -0.05em / ≥9 字 -0.09em。
        tv.letterSpacing = when {
            t.length <= 7 -> -0.02f
            t.length == 8 -> -0.05f
            else -> -0.09f
        }
        tv.textScaleX = 1f
        if (avail <= 0) return
        val p = tv.paint
        val w = p.measureText(t) + tv.letterSpacing * tv.textSize * (t.length - 1).coerceAtLeast(0)
        // 留 4% 余量：measureText 与实际排版有 hinting 差，贴边压会吃掉最后一个字符。
        if (w > avail * 0.96f) tv.textScaleX = (avail * 0.96f / w).coerceIn(0.55f, 1f)
    }

    /** 逐条更新：只重绑该行，不碰其他行、不重建列表。 */
    private fun updateDist(s: String, d: DistR?) {
        val r = rowData.find { it.it.s == s } ?: return
        r.d = d
        shells[s]?.let { sh -> bindRowShell(sh, r, pendingSyms.contains(s), confirmSym == s) }
    }

    /** 第三列「步长阈值」补取调度（只由 repaint 尾部在 UI 线程调）：只挑本地无值的行，
     *  跳过不支持的类型与冷却中的品种；真正取数在 runStepFill 单线程里串行，同时最多一条在飞。 */
    private fun scheduleStepFill() {
        if (destroyed || stepFillRunning) return
        val now = System.currentTimeMillis()
        val need = ArrayList<String>()
        for (r in rowData) {
            val s = r.it.s
            if (s.isEmpty()) continue
            val t = MktData.symType(s)
            if (t.isEmpty() || t == "unsupported") continue       // 不支持的类型不打接口
            if (MktData.stepThresholdCached(s) != null) continue   // 已经有值：不打扰
            val at = stepRetryAt[s] ?: 0L
            if (now - at < stepFillRetryMs) continue               // 刚试过没算出来：冷却中
            need.add(s)
        }
        if (need.isEmpty()) return
        stepFillRunning = true
        try {
            stepFill.execute { runStepFill(need) }
        } catch (_: Exception) {
            stepFillRunning = false   // 已 shutdown（面板销毁）就作罢
        }
    }

    /** 串行补取：一条一条发，回来再发下一条；成功就地刷该行，失败记冷却。 */
    private fun runStepFill(targets: List<String>) {
        try {
            for (s in targets) {
                if (destroyed) break
                if (MktData.stepThresholdCached(s) != null) continue
                val done = java.util.concurrent.CountDownLatch(1)
                var got = false
                try {
                    MktData.stepThresholdAsync(s) { r ->
                        val v = r.v
                        if (v != null && v > 0.0) {
                            got = true
                            act.runOnUiThread { paintStepCell(s, v) }
                        }
                        done.countDown()
                    }
                } catch (_: Exception) {
                    done.countDown()
                }
                done.await(stepFillTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                // stepRetryAt 只在 UI 线程读写。
                if (!got) { val miss = s; act.runOnUiThread { stepRetryAt[miss] = System.currentTimeMillis() } }
                Thread.sleep(stepFillGapMs)
            }
        } catch (_: InterruptedException) {
        // 面板销毁 → 收工
        } finally {
            // destroyed 也只在 UI 线程读写（scheduleStepFill 读，收尾写）。
            act.runOnUiThread { stepFillRunning = false }
        }
    }

    /** 阈值到货：只改这一行第三列，不动排序、不重建列表；值/色/字号/压缩口径与 bindRowShell 那一格同源。 */
    private fun paintStepCell(s: String, v: Double) {
        val sh = shells[s] ?: return
        if (sh.boundSym != s) return
        sh.sc.text = MktData.mkFmt(v * 100.0) + "%"
        sh.sc.setTextColor(act.attrColor("colorInk"))
        sh.sc.textSize = TS(R.dimen.fs_title)
        sh.sc.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        fitTextScale(sh.sc, colW)
    }
    private var hidden = true
    /** 面板已销毁：与「不可见」不同 —— 不可见只是不画，销毁后不许再提交活（distExecutor 已 shutdown）。 */
    private var destroyed = false
    private var distSeq = 0

    // 后台派生固定 4 个 HTTP 槽位，空闲 30s 回收。
    private val distExecutor = java.util.concurrent.ThreadPoolExecutor(
        4, 4, 30L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(),
        java.util.concurrent.ThreadFactory { r ->
            Thread(r, "FavDistWorker").apply { isDaemon = true }
        }
    ).apply { allowCoreThreadTimeOut(true) }
    private val delayedDistStarts =
        java.util.Collections.synchronizedSet(mutableSetOf<Runnable>())
    /** 按品种的独立拨动序号（键 = canonicalSym）：只淘汰同品种旧结果，不参与整表 distSeq；只在 UI 线程读写。 */
    private val skipSeq = HashMap<String, Int>()

    /** 正在取数的品种集合（键 = canonicalSym）：与「真的没有」分开，否则「还没取到」会被当缺源误标。
     *  只记录状态；任务仍由 distExecutor 限 4 个 worker，用 synchronizedSet 免加 import。 */
    private val pendingSyms = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    // 第三列按需补取：一次一条、串行、错峰 400ms，到货只刷该行那一格 —— 落盘只发生在行情页/计算页，
    // 没进过行情页的行否则永远显「—」。不新增数据源、不加并发，缓存语义全在 MktData。
    private val stepFill = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "FavStepFill").apply { isDaemon = true }
    }
    /** UI 线程写：补取轮在跑就不重复开轮。 */
    @Volatile private var stepFillRunning = false
    /** 试过但没算出来的品种 → 下次允许再试的时刻（10 分钟冷却）：没有它每帧 repaint 都从第一个缺值品种重来。 */
    private val stepRetryAt = HashMap<String, Long>()
    private val stepFillGapMs = 400L                 // 两条之间错峰
    private val stepFillRetryMs = 10 * 60 * 1000L    // 失败品种的冷却
    private val stepFillTimeoutMs = 30 * 1000L       // 单条等待上限（取数腿首尾各 10s + 竞速余量）

    // 统一轮的在飞清单（品种|周期）：行情页据此不自己开第二口；只在 UI 线程读写，各任务收尾销账。
    private val roundPending = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    // 第二本账：已开飞的。整轮作废时「没开飞」要摘账让行情页自己顶上，「已开飞」留着让它继续等。
    private val roundStarted = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** 在飞清单键 = 轮次|品种|周期：带轮次才能保证收尾只销自己那笔，否则行情页会白等 18s。 */
    private fun roundKey(gen: Int, sym: String, tf: String): String =
        gen.toString() + "|" + MktData.canonicalSym(sym) + "|" + tf

    /** 统一轮对 (sym, tf) 的状态：0=不管 / 1=已开飞 / 2=已登记未开飞；「此刻真在取」另问 MktData.inFlightFor。 */
    fun roundState(sym: String, tf: String): Int {
        val suffix = "|" + MktData.canonicalSym(sym) + "|" + tf
        synchronized(roundStarted) { if (roundStarted.any { it.endsWith(suffix) }) return 1 }
        synchronized(roundPending) { if (roundPending.any { it.endsWith(suffix) }) return 2 }
        return 0
    }

    private fun dp(v: Float): Float = act.resources.displayMetrics.density * v

    // 字号走 dimens.xml；sp 用 scaledDensity 换算，跟随系统字号。
    private fun TS(id: Int): Float = t102sp(act, id)

    // ---------- 候选列表 ----------
    // 不新增色值/字号 token：色走 ?attr/(act.attrColor)，字号走 TS，间距走 SPACE_*。

    /** 候选行三态：可加 / 本次展示期内刚加入 / 已在自选（后两者不可点）。 */
    private enum class SugState { ADDABLE, ADDED, IN_LIST }

    /** 本次展示周期内刚加入的 code：不持久化；收起后再搜同一码由 IN_LIST 分支承担。 */
    private val addedSinceOpen = linkedSetOf<String>()

    // 间距逐值取 dimen，禁止档外值。
    private fun dimenPx(id: Int): Int = act.resources.getDimensionPixelSize(id)

    // 行高下限 52dp，实际 = 12 + 34(chip) + 12 = 58dp。
    private val sugRowMinH: Int get() = dp(52f).toInt()

    // 定列宽：代码列 7em@fs_title、第二列 6em@fs_note；字放大靠 ellipsize=END 不破版。
    private val sugSymMaxW: Int get() = dp(95.8f).toInt()
    private val sugTagMaxW: Int get() = dp(68.4f).toInt()

    // chip / ＋ 的高与最小宽 = 34dp（药丸组件规格值，不在间距刻度上）。
    private val sugChipMin: Int get() = dp(34f).toInt()

    /** 药丸底（chip / 徽标）在 Kotlin 里现做，不落 drawable：fill/stroke 全走 act.attrColor（?attr/），
     *  明暗两态自动成立；主题切换经 recreate() 整批重建。 */
    private fun pill(fill: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999f)          // 药丸：半径远大于半高，被系统夹到半高
            setColor(fill)
            if (stroke != null) setStroke(dp(1f).toInt(), stroke)
        }

    /** 带按压态的药丸（＋）：按压 = 换深一档实底。 */
    private fun pillPressed(fill: Int, pressed: Int): StateListDrawable =
        StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pill(pressed))
            addState(intArrayOf(), pill(fill))
        }

    // 空态块内边距：左右 space_4、上 space_4、下 space_3。
    private val sugEmptyPadH: Int get() = dimenPx(R.dimen.space_4)
    private val sugEmptyPadTop: Int get() = dimenPx(R.dimen.space_4)
    private val sugEmptyPadBottom: Int get() = dimenPx(R.dimen.space_3)

    /** 字重 600 是 API 28+，本项目 minSdk 26 ⟹ 统一退化 Typeface.BOLD(700)。 */
    private val tfSemi: Typeface get() = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)

    /** 真 600 字面（inter_semibold），只给「同一串里只有数字是 semibold」用；取不到时退化成只换色。
     *  不用 StyleSpan(BOLD)：合成加粗会把相连的 CJK 一并顶厚。 */
    private val interSemi: Typeface? by lazy {
        try {
            act.resources.getFont(R.font.inter_semibold)
        } catch (_: Exception) {
            null
        }
    }

    /** t131 四态：fetching→load / 自选空→empty / 有命中→ok / 腿非空且一条没投成→err。
     *  空数据 ≠ 源不可达：单品种缺值在 ok 下显示「—」；全 skipped 也算 ok。
     *  腿按行情页当前品种取，不拿别品种的腿定 err/ok。 */
    private fun t131PaintState() {
        val n = try { FavStore.get(act).map { it.s }.distinct().size } catch (_: Exception) { 0 }
        // 按品种取腿（MktData.legsOf）：口径取行情页当前品种 mkt.curSym()，不拿别品种的腿定 err/ok。
        val legs = MktData.legsOf(mkt.curSym())
        // 必须看 MktData.fetching：lastLegs 是上一次已完成的结果，否则分不出「正在取」与「取完了全挂」。
        val fetching = MktData.fetching
        val anyHit = legs.any { it.hit }
        // 「有腿确实被投过」= 至少一条 skipped==false。
        // 全 skipped 是「一条都没试」(被 10 分钟失败记忆排除),**不是源全挂**。
        val anyDispatched = legs.any { !it.skipped }
        val st = when {
            fetching -> "load"                                            // ① 取数中
            n <= 0 -> "empty"                                             // ② 自选为空
            !fetching && anyHit -> "ok"                                   // ③ 完成且有命中
            !fetching && legs.isNotEmpty() && !anyHit && anyDispatched -> "err"  // ④ 完成且全灭
            else -> "ok"                                                  // ⑤ 其余(含全 skipped)
        }
        fun show(v: View?, on: Boolean) { v?.visibility = if (on) View.VISIBLE else View.GONE }
        show(favEmptyV, st == "empty")
        // 骨架屏已退役：恒隐藏、列表恒可见（勿改回）。行值取 FavDist 旧值，进页首帧即出行。
        show(favSkelV, false)
        // 源状态行整块删除，恒 GONE；逐腿原因由各行的「—无源」承担，[st]/[t131State] 判定保留。
        show(favErrHeadV, false)   // 恒隐藏
        // 列表恒可见；空态时容器 0 高不占位，提示由 fav_empty 承担。
        favList.visibility = View.VISIBLE
        val prevState = t131State
        t131State = st
        show(favSrcRowV, false)   // 恒隐藏（同上，源状态行整块删除）
        show(favStateLineV, false)   // 恒隐藏 —— 源状态行 + 状态行，整块删除
        // 状态变了就重画行（repaint() 不回调本函数，不会递归）。
        if (prevState != t131State) repaint()
    }

    fun t112CallSrcRow() {
        paintSrcRow()
        t131PaintState()   // t131 四态; t132 判定改用 MktData.fetching
    }

    /** 屏底计数行「距支撑 实时 N / 无源 N · 待算 M」：三者互斥、合计 = 行数。
     *  liveN = 有 fresh 值且非 60s 落盘旧值；noneN = 非 pending 但无值；waitN = pendingSyms.size。
     *  pending 必须先判，否则同一条会被重复计数。 */
    /** 只换字形不动尺寸/颜色，用真 600 字面；不用合成 StyleSpan(BOLD)。 */
    private class SemiTypefaceSpan(private val tf: Typeface?) :
        android.text.style.MetricAffectingSpan() {
        override fun updateDrawState(ds: android.text.TextPaint) { if (tf != null) ds.typeface = tf }
        override fun updateMeasureState(ds: android.text.TextPaint) { if (tf != null) ds.typeface = tf }
    }

    private fun paintCountLine(live: Int, noneN: Int, wait: Int, total: Int) {
        val tv = favCountV ?: return
        // 总数必须用调用方传的真实行数 rows.size，不能由三态求和推（stale 行不计任何一态，会少算）。
        // 这一行是两层颜色，不是整段同色：只把数字套 colorInk + Inter SemiBold 两层 span，其余字符吃 view 的 colorSub。
        // 「共 N 个品种」与「待算 N」里的 N 同样套这一层；待算档是本 App 的补充计数，跟着同一套写法走。
        val ink = act.attrColor("colorInk")
        val semi = interSemi
        val sb = SpannableStringBuilder()

        fun plain(s: String) {
            sb.append(s)
        }

        fun number(n: Int) {
            val start = sb.length
            sb.append(n.toString())
            sb.setSpan(
                ForegroundColorSpan(ink), start, sb.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(
                SemiTypefaceSpan(semi), start, sb.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        plain("距支撑 实时 "); number(live)
        plain(" / 无源 "); number(noneN)
        if (wait > 0) { plain(" · 待算 "); number(wait) }
        if (total > 0) { plain(" · 共 "); number(total); plain(" 个品种") }
        tv.text = sb
        // 空列表时也照常显示 0/0：稿把这一行**常驻**渲染（v2.html:1642 不在 st!=='ok' 条件里）。
        tv.visibility = View.VISIBLE
    }

    fun paintSrcRow() {
        // 用户已裁定删除源状态行：本函数什么都不画，只把这个行节点与它的展开明细置 GONE。
        // 保留空实现是因为调用点有多处（repaint / t112CallSrcRow）；删函数要连带改每一处调用。
        // 若日后要恢复：去掉下面两行 GONE，并恢复 t131PaintState 里对应的 show(...) 条件。
        favSrcRowV?.visibility = View.GONE
        favSrcDetailV?.visibility = View.GONE
    }

    // ---------- 候选行 · sugRow 骨架 ----------
    // 候选行走本函数（定列三段 + 三态状态列）；自选列表的行装配在 repaint()/createRowShell，不走这里。
    // 结构：行根(可点=去行情页) [ pick(weight=1, 可点=去行情页) 代码列 + 第二列 ] [ 状态列 ]；
    // 状态列 ADDABLE=「＋」Button / ADDED=「已加入自选」chip / IN_LIST=「已在自选」chip（后两者非可点、纯反馈）。
    // 代码列保留 monospace（避免 0/O 混淆），且不套 600：稿字重是 --fw-medium(500) ⟹ 取 plex_mono_medium 面。
    private fun sugRow(
        it: SugItem,
        st: SugState,
        last: Boolean,
        go: () -> Unit,
        add: () -> Unit
    ): View {
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
            minimumHeight = sugRowMinH
            // 行内边距：上下 space_3、左右 space_4；行高 = 12+34(chip)+12 = 58dp，minimumHeight 52 只作下限。
            val p = dimenPx(R.dimen.space_4)
            val pv = dimenPx(R.dimen.space_3)
            setPadding(p, pv, p, pv)
            // 行间 1dp 发丝；**末行不画线**（收口交给容器自己的 1dp 描边，见 fav_sug_row_line.xml 注释）。
            if (!last) setBackgroundResource(R.drawable.fav_sug_row_line)
            isClickable = true
            isFocusable = true
            // 补 contentDescription：行自身此前对读屏无声，取行代码而非中文名。
            contentDescription = "直达 " + it.s + " 行情页"
            // 整行换层 = colorSurface2（setBackgroundColor，不再开带线 drawable：换层行本来就不该有分隔线）。
            if (st == SugState.ADDED) setBackgroundColor(act.attrColor("colorSurface2"))
        }
        val pick = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isClickable = true
            isFocusable = true
        }
        val sym = TextView(act).apply {
            text = it.s
            textSize = TS(R.dimen.fs_title)
            setTextColor(act.attrColor("colorInk"))
            typeface = resources.getFont(R.font.plex_mono_medium) // 取 IBM Plex Mono 500 面（与稿同源）；用户裁定保留等宽
            letterSpacing = 0.03f                               // letterSpacing 单位是 em
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            minWidth = sugSymMaxW                            // 徽标列真正对齐：代码列吃固定宽度，不随代码长短抖动
            maxWidth = sugSymMaxW
            paint.isSubpixelText = true
            fontFeatureSettings = "tnum"                        // tnum：上下行代码右缘对齐
        }
        val tg = TextView(act).apply {
            // 第二列：中文名走文字列、市场标签走徽标，两块不再拼进一个 TextView。
            val nm = MktSuggest.favName(it.s).trim()
            val mk = it.tag.trim()
            val marketTags = setOf("币", "贵金", "美股", "韩股", "商品", "美债", "不支持")
            val isMarket = mk in marketTags
            text = when {
                nm.isNotEmpty() && mk.isNotEmpty() && nm != mk && !isMarket -> "$nm·$mk"
                nm.isNotEmpty() -> nm
                !isMarket -> mk
                else -> ""
            }
            textSize = TS(R.dimen.fs_note)
            setTextColor(act.attrColor("colorSub"))
            // 徽标列对齐：市场品种把文字区固定成同一宽度（60dp，容得下 4 字名），
            // 市场行恒占位（无名留空），徽标起笔只由列宽决定。
            val marketNameW = dp(60f).toInt()
            val nameW = if (isMarket) marketNameW else sugTagMaxW
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            minWidth = nameW
            maxWidth = nameW
            layoutParams = LinearLayout.LayoutParams(
                nameW,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dimenPx(R.dimen.space_2) }
            if (text.isEmpty() && !isMarket) visibility = View.GONE
        }
        // 市场标签徽标与自选行 badge 同形：colorSurface2 实底药丸 + ink-sub 字，fs_micro / 上下 1dp、左右 space_1。
        val marketBadge: TextView? = run {
            val mk = it.tag.trim()
            val marketTags = setOf("币", "贵金", "美股", "韩股", "商品", "美债", "不支持")
            if (mk !in marketTags) null else TextView(act).apply {
                text = mk
                textSize = TS(R.dimen.fs_micro)          // 稿 --fs-micro = 11sp
                setTypeface(tfSemi)                      // 方向 B §6.7 徽标 = 600
                setTextColor(act.attrColor("colorSub"))
                maxLines = 1
                // 徽标 = surface-2 实底药丸（不再是透明底 + 1dp 描边 + r4）。
                background = pill(act.attrColor("colorSurface2"))
                val ph = dimenPx(R.dimen.space_1)        // 稿 padding: 1px var(--sp-1)
                val pv = dp(1f).toInt()
                setPadding(ph, pv, ph, pv)
                // 徽标不许被尾巴挤到截字：ellipsize=END 兜底 + minWidth 锁自然宽，leftMargin 取 space_1。
                ellipsize = android.text.TextUtils.TruncateAt.END
                val badgeNatW = Math.ceil(paint.measureText(mk).toDouble()).toInt() + 2 * ph
                minWidth = badgeNatW
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dimenPx(R.dimen.space_1) }
            }
        }
        pick.addView(sym)
        pick.addView(tg)
        if (marketBadge != null) pick.addView(marketBadge)
        row.addView(pick)

        val tail: View = when (st) {
            SugState.ADDABLE -> TextView(act).apply {
                // 用 TextView 不用 Button：Button 的 48dp 最小高会顶高整行；三态尾巴同构（minWidth/minHeight 32dp、space_3 内边距）。
                text = "＋"
                textSize = TS(R.dimen.fs_title)
                setTypeface(tfSemi)
                // ＋ = 主色实底药丸 + on-accent 字，唯一可点：实底=可点 / 浅底=已加入 / 内嵌=惰性。
                setTextColor(act.attrColor("colorOnPrimary"))
                background = pillPressed(act.attrColor("colorAccentFill"), act.attrColor("colorAccentPressed"))
                contentDescription = "添加到自选：" + it.s
                val p = dimenPx(R.dimen.space_3)
                setPadding(p, 0, p, 0)
                gravity = Gravity.CENTER
                minWidth = sugChipMin
                minHeight = sugChipMin
                isClickable = true
                isFocusable = true
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT)
                // 三态 chip 左距 space_1(4dp)：与徽标 leftMargin 合计让出 12dp，抵住 ADDED 态的 11.1dp 缺口。
                lp.leftMargin = dimenPx(R.dimen.space_1)
                layoutParams = lp
            }
            SugState.ADDED -> TextView(act).apply {
                text = "已加入自选"
                textSize = TS(R.dimen.fs_note)
                setTypeface(tfSemi)
                // 已加入 = 主色浅底药丸 + accent 字，非可点；全局最薄对比度 4.51:1，已登记不另改。
                setTextColor(act.attrColor("colorAccentText"))
                background = pill(act.attrColor("colorAccentSoft"))
                val p = dimenPx(R.dimen.space_3)
                setPadding(p, 0, p, 0)
                gravity = Gravity.CENTER
                minWidth = sugChipMin
                minHeight = sugChipMin
                // 补 contentDescription（纯反馈，无 clickListener/selector）。
                contentDescription = "已加入自选：" + it.s
            }
            SugState.IN_LIST -> TextView(act).apply {
                text = "已在自选"
                textSize = TS(R.dimen.fs_note)
                // 方向 B §2.4-3.9：已在自选 = **中性内嵌药丸（惰性）** = 底 colorSurface2 + 字 ink-faint。
                setTextColor(act.attrColor("colorFaint"))
                background = pill(act.attrColor("colorSurface2"))
                val p = dimenPx(R.dimen.space_3)
                setPadding(p, 0, p, 0)
                gravity = Gravity.CENTER
                minWidth = sugChipMin
                minHeight = sugChipMin
                // 与 ADDED 相同：补 contentDescription。
                contentDescription = "已在自选：" + it.s
            }
        }
        if (tail.layoutParams == null) {
            // ADDED / IN_LIST 两个 chip 没自带 LayoutParams，这里补左距（space_1）。
            tail.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dimenPx(R.dimen.space_1) }
        }
        if (st == SugState.ADDABLE) {
            // ＋自己先消费点击（「stopPropagation 等价物」：子 View 先消费，行根的 go 不会再跑）。
            tail.setOnClickListener { add() }
        }
        // ⚠ 两个 chip 是**纯反馈**：不设 clickListener、不挂 selector（对照表 §4 状态列口径）。
        row.addView(tail)

        pick.setOnClickListener { go() }
        row.setOnClickListener { go() }   // 点行右半（状态列之外）也去行情页
        return row
    }

    // ---------- 删除交互（入口只有一处）----------
    // 行根长按 → 行内确认条 → [删除]。侧滑与长按 600ms、askDelete 弹窗均已退役，勿加回。

    /** 稿 L395: 零值渲染 "0.00%" **不加 + 号** —— "+0.00%" 是 App 自己的加法。 */
    private fun fmtPct(v: Double): String =
        (if (v > 0) "+" else "") + String.format(Locale.US, "%.2f", v) + "%"

    /** 稿 L374 zero = !none && Math.abs(dist)<1e-9 */
    private fun isZero(d: DistR?): Boolean = d != null && d.ok && Math.abs(d.pct) < 1e-9

    /** stale/weak 同源，阈值 60s（沿用 paintDist 既有值，勿擅自改）。 */
    private fun isStale(d: DistR?): Boolean =
        d != null && d.ok && d.ts > 0L && System.currentTimeMillis() - d.ts > 60_000L

    /** flag 四态拆成 flagOf(文字) + paintFlag(画字)：flagTv 是否画出与行高读同一个判据。
     *  paintFlag 必须在 dc.tag 挂好之后调用，否则整段是死代码。 */
    // none 文案只有「—无源」；pending 第四态「待取数」必须排在 none 之前——pending 时 d 必为 null，
    // 否则「还没取到」会被当成「没有」并误标红。
    private fun flagOf(d: DistR?, pending: Boolean = false): String = when {
        pending           -> "待取数"
        d == null || !d.ok -> "—无源"
        // 行内不再显示「旧 N 分钟前」：新鲜度在行情页价格卡显示；「stale 必须先于 zero」的次序作废。
        // isStale() 保留：它仍是屏底计数行「实时数」的判据（60s 阈值，别改）。
        isZero(d)         -> "支撑线上"                                // 稿 L379
        else              -> ""
    }

    private fun paintFlag(dc: TextView, d: DistR?, pending: Boolean = false) {
        val fv = dc.tag as? TextView ?: return
        val txt = flagOf(d, pending)
        fv.text = txt
        fv.visibility = if (txt.isEmpty()) View.GONE else View.VISIBLE
    }

    // dc 取值口径：pct>0 → colorPrimary；pct<0 → colorFaint（不染跌红）；pct==0 → colorInk。
    // 无底色、无圆角药丸、无 minWidth；无值时写「—」+ colorFaint。
    /** @param pending 该行是否正在取数：只让 flagOf/paintFlag 区分「还没取到」，不改变取值/配色分支。 */
    private fun paintDist(dc: TextView, d: DistR?, pending: Boolean = false): TextView {
        if (d == null || !d.ok) {
            // 无值文案「—无源」由 paintFlag 画在第二行，以 --ink3 渲染。
            dc.text = "—"
            // blankD 这一档必须显式给色：否则沿用主题默认 textColor，与同行的「—」(colorFaint) 不同深浅。
            dc.setTextColor(act.attrColor("colorFaint"))
            paintFlag(dc, d, pending)
            return dc
        }
        if (d.ok) {
            val base = fmtPct(d.pct)
            // 数字一行，flag 另起一行（flagTv）。
            dc.text = base
            // flag 四态：none 走上面的 early return；zero 标「支撑线上」；stale 档不显示。
            paintFlag(dc, d, pending)   // 稿 L378 前缀 / L379 零值, 逻辑集中在 paintFlag
            // 时效提示只放在第二行 flag 里，三格数字本身不降色，也不用 alpha 弱化旧值。
            dc.alpha = 1f
            // 距支撑是纯数字（fs_title + BOLD），无药丸底色，涨跌语义由颜色承担；行内不标「旧」、不弱化。
            run {
                // 配色：正 = colorPrimary（紫），负 = colorFaint（灰白，不染跌红），零 = colorInk。
                // 语义：距支撑不是涨跌，是离支撑还有多远（红只属于涨跌）。
                dc.setTextColor(
                    when {
                        d.pct > 0 -> act.attrColor("colorPrimary")
                        d.pct < 0 -> act.attrColor("colorFaint")
                        else -> act.attrColor("colorInk")
                    })
            }
            // 字号 fs_title(16sp)；bindRowShell 末尾是最终写者，这里保持同源以免两处口径分叉。
            dc.textSize = TS(R.dimen.fs_title)
            dc.setTypeface(dc.typeface, Typeface.BOLD)
            // 不设 minWidth：列宽只由 gridColLp 的 weight 决定。
            dc.maxLines = 1
            dc.setPadding(0, dp(8.6f).toInt(), 0, dp(8.6f).toInt())
            dc.background = null      // t110:去掉圆角药丸底色
        }
        return dc
    }
    /** 行第二行的徽章：恒为市场类型，不放中文名（中文名已在标题行）。 */
    private fun favSubLine(t: String): String = FavStore.tag(t)

    /* 列网格等分：表头（page_fav.xml 的 fav_head）与行内用同一份几何 = 每列 width=0 + weight=1。
     *  可用宽度 = 屏幕宽 − 页面列左右 padding(space_2×2) − 行内左右 padding(space_1×2)，再四等分；
     *  三列（品种 : 距支撑 : 步长阈值）总权重仍是 4 ⟹ 两个数值列各占四分之一，colW 判据不变。 */

    /** 四等分网格的一列：`width=0 + weight=1`（= 稿的 `minmax(0,1fr)`）。 */
    private fun gridColLp() =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    /** 品种列 width=0 + weight=2（三列 2:1:1）：与 gridColLp ×2 合计仍是 4 个权重单位，
     *  两个数值列各占四分之一（= colW），与 page_fav.xml 表头 weight 2:1:1 逐格相等。 */
    private fun nameColLp() =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f)

    /** 每列可用宽度（px）。见上方算式。 */
    private val colW: Int get() {
        val usable = act.resources.displayMetrics.widthPixels -
            2 * dimenPx(R.dimen.space_2) - 2 * dimenPx(R.dimen.space_1)
        return usable / 4
    }

    // 行 view：建壳一次（createRowShell）、绑数据多次（bindRowShell）。
    // 点/长按只挂行根 root，子控件全部剥掉点击与焦点，触摸一律到行根。
    private class RowShell(
        val root: LinearLayout,
        val fname: TextView,
        val bd: TextView,
        val codeTv: TextView,
        val fsub: LinearLayout,
        val dc: TextView,
        // 第三列「步长阈值」值格（表头 fav_sort_step 下方那一列）。
        val sc: TextView,
        // 行内确认条：平时 GONE，长按才展开。
        val strip: LinearLayout,
        val stripTxt: TextView,
        val stripCancel: TextView,
        val stripDel: TextView
    ) {
        var boundSym: String? = null
    }

    /** 建行壳:只搭结构、不填数据(数据走 bindRowShell)。子控件全部剥掉点击与焦点。 */
    private fun createRowShell(): RowShell {
        // 行容器 padding：flag ? 11dp : 16dp；首帧按无 flag 建，bind 时按实际 flag 重算。
        val ph = dp(16f).toInt()
        // 行内容（横向列）；外层再包一个纵向 root，下面挂行内确认条。
        val content = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // 内边距只能有一处：行高与横向内缩全部由外层 root 的 setPadding(ph, pv) 承担，这里必须归零，
            // 否则横向 double、列全被挤向中间。
            // 线也只能有一处：borderBottom 画在有内边距的外层 root 上。
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
            // 这里必须 NOT clickable：点击/长按的唯一主人是外层 root；content 若 clickable 会把触摸就地吃掉。
            isClickable = false
            isFocusable = false
        }
        val pick = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isClickable = false
            isFocusable = false
        }
        val fcol = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            // 等分网格的第一列（品种列）。
            layoutParams = nameColLp()
            isClickable = false
            isFocusable = false
        }
        val fname = TextView(act).apply {
            setTypeface(typeface, Typeface.BOLD)
            // 品种名/代码/徽标一律 nowrap + 超长省略号。
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            isClickable = false
            isFocusable = false
        }
        fcol.addView(fname)
        // 第二行容器：徽标 + 代码同一行，充满品种列。
        val fsub = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val p = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
            p.topMargin = dp(4f).toInt()          // 稿 v2.html:1208 marginTop:4
            // 行底呼吸由整行 pv 承担，这里只留 topMargin（不再额外垫 bottomMargin）。
            layoutParams = p
            isClickable = false
            isFocusable = false
        }
        // 第二行品类徽章：colorSurface2 实底药丸（r999）+ ink-sub 字 + 600，走 ?attr/ 明暗两态自动成立；
        // 字号 fs_micro(11sp)、内边距上下 1dp、左右 space_1(4dp)（与候选行徽标同一条规则）。
        val bd = TextView(act).apply {
            setTextColor(act.attrColor("colorSub"))      // 方向 B --ink-sub
            textSize = TS(R.dimen.fs_micro)              // 稿 --fs-micro = 11sp
            setTypeface(tfSemi)                          // 方向 B §6.7 徽标 = 600
            maxLines = 1
            val padH = dimenPx(R.dimen.space_1)          // 稿 padding: 1px var(--sp-1)
            val pv = dp(1f).toInt()
            setPadding(padH, pv, padH, pv)
            background = pill(act.attrColor("colorSurface2"))
            isClickable = false
            isFocusable = false
        }
        fsub.addView(bd)
        val codeTv = TextView(act).apply {
            // A股交易所前缀可见；港股补零只发生在腾讯传输符号里。
            setTextColor(act.attrColor("colorSub"))       // 稿 --ink2
            textSize = TS(R.dimen.fs_note)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                // 徽标与代码间距取 8dp：徽标内边距是 dp（不跟系统字号）而徽标字与代码字是 sp（跟随），
                // 大字号下 5.7dp 会挤到代码首字母；另加 ellipsize，不许顶出列宽。
                marginStart = dp(8f).toInt()
            }
            isClickable = false
            isFocusable = false
        }
        fsub.addView(codeTv)
        fcol.addView(fsub)
        // 时效画在【距支撑这一列下面】，dc 包一层纵向容器。
        val dcol = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            // 距支撑右对齐（稿 v2.html:1193）。
            gravity = Gravity.END or Gravity.CENTER_HORIZONTAL
            isClickable = false
            isFocusable = false
        }
        val dc = TextView(act).apply {
            isClickable = false
            isFocusable = false
        }
        // 稿 L397-399: 时效 flag 另起一行(12sp, marginTop 4)。挂在 dc.tag 上,
        // bind 走 paintDist 只拿得到 dc,不引入第二个 map,免得两份真相。
        val flagTv = TextView(act).apply {
            textSize = TS(R.dimen.fs_note)
            maxLines = 1
            // 与上面的数字同一条右缘（稿 `.fav-cell--dist` 的 align-items: flex-end）。
            // 用 END 而非 CENTER：默认 MATCH_PARENT 宽下 CENTER 会落到列心。
            gravity = Gravity.END
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4f).toInt()
            }
            isClickable = false
            isFocusable = false
        }
        dc.tag = flagTv
        dcol.addView(dc)
        dcol.addView(flagTv)
        dcol.layoutParams = gridColLp()          // 2026-10-28 t2：等分网格的第二列（稿 `.g-dist`）
        // 行内三格：品种 + 距支撑 + 步长阈值，与表头 page_fav.xml 的 weight 2:1:1 逐格相等（一个排序键 = 一个数据列）。
        // 列等分（repeat(4,minmax(0,1fr)) + column-gap:0）⟹ 列间不插 spacer。
        // 第三列：步长阈值值格，gravity END 与表头 fav_sort_step 对齐，值只读已落盘数据。
        val scol = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            layoutParams = gridColLp()
            isClickable = false
            isFocusable = false
        }
        val sc = TextView(act).apply {
            maxLines = 1
            textSize = TS(R.dimen.fs_title)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(act.attrColor("colorInk"))
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(8.6f).toInt(), 0, dp(8.6f).toInt())
            background = null
            isClickable = false
            isFocusable = false
        }
        scol.addView(sc)
        pick.addView(fcol)
        pick.addView(dcol)
        pick.addView(scol)
        content.addView(pick)
        // 行内确认条：平时 GONE，长按才展开 ——「删除 {代码} {中文名}? [取消] [删除]」，眼睛不离开这一行。
        val stripTxt = TextView(act).apply {
            textSize = TS(R.dimen.fs_title)
            setTextColor(act.attrColor("colorInk"))
            layoutParams = LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isClickable = false
            isFocusable = false
        }
        val stripCancel = TextView(act).apply {
            text = "取消"
            textSize = TS(R.dimen.fs_title)
            setTextColor(act.attrColor("colorSub"))
            setPadding(dp(12f).toInt(), dp(8f).toInt(), dp(4f).toInt(), dp(8f).toInt())
        }
        val stripDel = TextView(act).apply {
            text = "删除"
            textSize = TS(R.dimen.fs_title)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(act.attrColor("colorRed"))
            gravity = Gravity.CENTER
            setPadding(dp(16f).toInt(), dp(7f).toInt(), dp(16f).toInt(), dp(7f).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10f)          // r9：收进 r-input 10dp（稿自选页无此元素 ⟹ 按三档口径）
                setStroke(dp(1f).toInt(), act.attrColor("colorRed"))
                setColor(Color.TRANSPARENT)
            }
        }
        val strip = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ph, dp(10f).toInt(), ph, dp(10f).toInt())
            // 底线只画在 root 上，这里不画：否则确认条展开时一行变两条线；默认隐藏，bind 里按 showConfirm 重算。
            visibility = View.GONE
            // 条体本身吞掉点击(别冒泡到整行跳行情),两个按钮各自接管。
            isClickable = true
            setOnClickListener { }
            addView(stripTxt)
            addView(stripCancel)
            addView(stripDel)
        }
        // itemView 根:纵向 = 行内容 + 确认条。
        // 底线通栏线挂在**行根**上（稿：每行下面一条），线必须跟着**有内边距**的容器走。
        // 行根不再有外缩：页面列自己吃 space_2，行内再吃 space_1 ⟹ 行文字离屏边 12dp。
        // 背景（底边发丝 / 末行无线）由 submitRows() 按「是不是最后一行」挂。
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
            isClickable = true
            isFocusable = true
            addView(content)
            addView(strip)
        }
        // 兜底：内容区所有后代都不接管点击与焦点（以后加新格子也不会漏）；确认条两个按钮除外。
        stripClickable(content)
        // 收益率/距离比两格已退役 ⟹ RowShell 不带 gc/rc。
        return RowShell(root, fname, bd, codeTv, fsub, dc, sc,
            strip, stripTxt, stripCancel, stripDel)
    }

    /** 递归剥掉一棵子树里所有 View 的点击/长按/焦点接管（不含根自己）。
     *  isLongClickable=false 是必须的：tooltipText 会把格子置成长可点，长可点即使 clickable=false
     *  也吞整次触摸 ⟹ 带提示的格子点不动（代价：tooltip 失效）。 */
    private fun stripClickable(root: View) {
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val c = root.getChildAt(i)
                c.isClickable = false
                c.isLongClickable = false
                c.isFocusable = false
                c.isFocusableInTouchMode = false
                stripClickable(c)
            }
        }
    }

    private fun applyResolvedName(sh: RowShell, symbol: String, tag: String) {
        val cnName = MktSuggest.favName(symbol)
        val showName = if (cnName.isNotEmpty() && cnName != symbol) cnName else symbol
        sh.fname.text = showName
        sh.root.contentDescription = "打开 " + showName + " 行情页"
        sh.fname.textSize = TS(R.dimen.fs_title).let { base ->
            when ((sh.fname.text?.length ?: 0)) {
                in 0..5 -> base
                6, 7 -> base * 0.85f
                else -> base * 0.60f
            }
        }
        sh.bd.text = favSubLine(tag)
    }

    /** 绑数据：行壳的全部数据赋值集中在这里。 */
    private fun bindRowShell(sh: RowShell, r: FavRow, pending: Boolean, showConfirm: Boolean) {
        sh.boundSym = r.it.s
        // 行高:flag 判据与 flagTv 同源 ⟹ 「flag 画出来了」与「行高跟着变了」不可能脱节。
        val flagged = flagOf(r.d, pending).isNotEmpty()
        // 行内边距：左右 space_1(4dp)（页面列 space_2 承担那 8dp，行文字离屏边 12dp，与表头、屏底计数行同一条基线）；
        // 垂直 space_4(16)，带 flag 的行降到 space_3(12)（让带时效行与普通行等高）。
        val pv = if (flagged) dimenPx(R.dimen.space_3) else dimenPx(R.dimen.space_4)
        val ph = dimenPx(R.dimen.space_1)
        sh.root.setPadding(ph, pv, ph, pv)
        // 标题/读屏标签/字号分档统一由 applyResolvedName 写（中文名优先，没有才回落代码）。
        applyResolvedName(sh, r.it.s, r.it.t)
        // 读屏标签「打开 {显示名} 行情页」由 applyResolvedName 写；标题恒墨，不再按 stale 置灰。
        sh.fname.setTextColor(act.attrColor("colorInk"))
        // 名字过长缩字号（≤5 字原大 / 6-7 字 ×0.85 / ≥8 字 ×0.60），不截断、不缩名；
        // 不用 autosize（本真机闪退，已永久弃用）。
        // 第二行恒显徽标 + 代码：标题即代码的行也照样显（BTC/ARM/IBM），代码因此在标题与徽标行各出现一次。
        // 徽章文本（市场类型）同样由 applyResolvedName 写。
        MktSuggest.lookupNameAsync(r.it.s) {
            if (sh.boundSym == r.it.s) applyResolvedName(sh, r.it.s, r.it.t)
        }
        sh.codeTv.visibility = View.VISIBLE
        sh.codeTv.text = FavStore.displaySym(r.it.s)
        // 距支撑：paintDist 写值并画 flag，随后统一 fs_title + fitTextScale 压缩兜底；不用 autosize。
        paintDist(sh.dc, r.d, pending)
        // 距支撑字号 fs_data(20sp) → fs_title(16sp)：与右两列同为 title 档，不再有「主角列大一档」的特例。
        // 「装得下」走 fitTextScale（字距三档 + paint.measureText 量出的宽度做横向压缩）：可用宽度 = 四等分网格的一列宽（colW，与屏宽联动）。
        // 压缩只压字形宽度，绝不出现省略号，也不用 ellipsize（用户要留单位）。
        sh.dc.textSize = TS(R.dimen.fs_title)

        // 第三列「步长阈值」：口径与排序键同源 —— 只读已落盘值（当天优先，其次最近一次成功值），绝不触发出网；
        // 无值显「—」（与表头键「无值沉底」同一批行）；格式 MktData.mkFmt(t * 100.0) + "%"。
        run {
            val sv = MktData.stepThresholdCached(r.it.s)
            sh.sc.text = if (sv == null) "—" else MktData.mkFmt(sv * 100.0) + "%"
            sh.sc.setTextColor(
                if (sv == null) act.attrColor("colorFaint") else act.attrColor("colorInk")
            )
            sh.sc.textSize = TS(R.dimen.fs_title)
            fitTextScale(sh.sc, colW)
            sh.sc.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }

        // dc 的 gravity 用 END：距支撑的数字与下面那行 flag 都贴列右缘，与表头「距支撑」按钮右缘同线。
        // 不用 CENTER：纵向 LinearLayout 里 addView 默认给 MATCH_PARENT 宽，居中会把数字推到列心。
        sh.dc.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        sh.dc.maxLines = 1
        fitTextScale(sh.dc, colW)
        // 8.6dp 是档外值（刻度里没有）⟹ 收到 space_2 = 8dp。
        sh.dc.setPadding(0, dimenPx(R.dimen.space_2), 0, dimenPx(R.dimen.space_2))
        sh.dc.background = null
        // 距支撑语义色落在**最后一次写入**：paintDist 在函数开头设过一次会被主题默认色压过，
        // 这里在对 sh.dc 的全部操作之后重新落色，保证它是最终写者。
        // 口径：正=紫 colorPrimary / 负=灰白 colorFaint / 零=墨 colorInk。
        r.d?.takeIf { it.ok }?.let { dd ->
            sh.dc.setTextColor(
                when {
                    dd.pct > 0 -> act.attrColor("colorPrimary")
                    dd.pct < 0 -> act.attrColor("colorFaint")
                    else -> act.attrColor("colorInk")
                })
        }
        // 收益率格与收益比格整体退役：行内只剩「品种 + 距支撑 + 步长阈值」三格。
        // 任何格都不许设 tooltip：它会把该 View 置为 longClickable 而接管整次触摸，行根收不到点击；
        // 绑定时要从 root 的第一个子孩子（content）整块再剥一次。
        stripClickable(sh.root.getChildAt(0))
        // C 版行内确认条:展开时显示「删除 {代码} {中文名}? [取消] [删除]」。
        sh.strip.visibility = if (showConfirm) View.VISIBLE else View.GONE
        if (showConfirm) {
            val cn2 = MktSuggest.favName(r.it.s)
            val disp2 = if (cn2.isNotEmpty() && cn2 != r.it.s) cn2 else r.it.s
            sh.stripTxt.text = "删除 ${FavStore.displaySym(r.it.s)} $disp2？"
            sh.stripCancel.setOnClickListener { setConfirm(null) }
            sh.stripDel.setOnClickListener {
                setConfirm(null)
                FavStore.remove(act, r.it.s)
                repaint()
            }
        }
    }

    fun repaint() {
        val a = FavStore.get(act)
        // 副标故意不接线：稿说这条副标已被删、要不要补等用户拍板 ⟹ fav_subtitle 恒 gone、不占高。
        // 若用户要补：① page_fav.xml 的 fav_subtitle 去掉 visibility="gone"；② 在这里重新实现并调用。
        if (a.isEmpty()) {
            // 空列表时照样走 t131PaintState，让 fav_empty 显示出来（提前 return 会让它永远 GONE）。
            t131PaintState()
            // 空态下计数行照常显示（稿 v2.html:1642 是常驻渲染），读作「距支撑 实时 0 / 无源 0」。
            paintCountLine(live = 0, noneN = 0, wait = 0, total = 0)
            return
        }
        // 每个品种用自己存的窗口 gridcalc_win_v1[f.s]（唯一真源），无记录回落 ("M" to 20)；
        // 用全局窗口会让改任一品种时全表 key 变化、缓存全 miss，且每行显示与存档不一致。本函数只做展示，不发请求。

        // 中文名由 MktSuggest.favName 提供；自选行排版为「中文名 · 徽章 · 代码」。
        // 收益比列已退役 ⟹ Row 不带 ratio。
        data class Row(val it: FavItem, val d: DistR?, val m: RowMeta)
        // 冷启动/断网首帧：display() 兜底沿用持久化旧值，不先画无源；记录侧元数据恒空（网格计算已下线）。
        val rows = a.map { f ->
            // 存一份给汇总条（与列表同源）：两者都经 FavDist.shown() 读取，本函数不发请求。
                // 逐行取窗口：gridcalc_win_v1[s]（唯一真源），无记录回落 ("M" to 20)。
            val (tf, n) = mkt.distWin(f.s)
            val d = FavDist.shown(f.s, tf, n)
            // 网格计算下线后不再有网格记录 ⟹ 收益比恒空（RowMeta.gain 恒 null）。
            val m = RowMeta(null)

            Row(f, d, m)
        }
        // 稿§2 排序：按当前列；无值行恒沉底（升序降序都沉底）。
        val sort = FavStore.getSort(act)
        val dir = sort.substringAfter(':')
        // getSort 只可能返回 dist|step + asc|desc，不存在 "off" —— 不要再加回「排序关闭」分支。
        val sorted = run {
            when (sort.substringBefore(':')) {
                "step" -> {
                    // 步长阈值只读本地已落盘值；没有值的行沉底，且排序绝不触发出网。
                    val cached = { r: Row -> MktData.stepThresholdCached(r.it.s) }
                    val key = { r: Row -> cached(r) ?: 0.0 }
                    val have = rows.filter { cached(it) != null }
                    val none = rows.filter { cached(it) == null }
                    val sw = if (dir == "asc") have.sortedBy { key(it) }
                    else have.sortedByDescending { key(it) }
                    sw + none
                }
                else -> {
                    val has = { r: Row -> r.d != null && r.d.ok }
                    val key = { r: Row -> Math.abs(r.d?.pct ?: 0.0) }
                    val with = rows.filter { has(it) }
                    val without = rows.filter { !has(it) }
                    val sw = if (dir == "asc") with.sortedBy { key(it) }
                    else with.sortedByDescending { key(it) }
                    sw + without
                }
            }
        }
        // 屏底计数行。三个数互斥（判据见 paintCountLine）。
        val liveCnt = rows.count { it.d != null && it.d.ok && !isStale(it.d) }
        val pendCnt = rows.count { pendingSyms.contains(it.it.s) }
        val noneCnt = rows.count {
            !pendingSyms.contains(it.it.s) && (it.d == null || !it.d.ok)
        }
        paintCountLine(live = liveCnt, noneN = noneCnt, wait = pendCnt, total = rows.size)
        // 整单换数据：submitRows 逐行重绑/新增，不整块 removeAllViews。行的底边在行壳里（见 createRowShell）。
        submitRows(sorted.map { FavRow(it.it, it.d, it.m) })
        // 第三列「步长阈值」：本行没有已落盘值就排队补取（串行、错峰、到货就地刷该行）；
        // 必须放在 submitRows 之后：补取按这一轮绑好的 rowData 挑品种。
        scheduleStepFill()
    }

    // 逐个品种按各自存的窗口重算；强制拉取失败时不得刷新旧时间戳。
    // onShow 只画已存的值；前台取数节奏归 MainActivity。
    // `only` 限定本次更新的范围；net=true 绕过缓存做真刷新。
    fun refreshFavDist(
        bg: Boolean = false,
        only: Set<String>? = null,
        net: Boolean = false,
        extraTargets: List<MktTarget> = emptyList()
    ) {
        val all = FavStore.get(act).map { it.s }.distinct()
        val syms = if (only == null) all else all.filter { it in only }
        // 统一拉取然后分发：这一轮的目标 = 自选表每一行 ∪ 行情页当前品种（extraTargets），一次出网轮拉齐。
        // 谁都不许自己再开一口（行情页不得在缓存命中时单独再发 /info）。
        val jobs = ArrayList<MktTarget>(syms.size + extraTargets.size)
        for (s in syms) {
            val (tf, n) = mkt.distWin(s)
            jobs.add(MktTarget(s, tf, n, asRow = true))
        }
        for (t in extraTargets) {
            // 同一品种同一周期只拉一次（自选行已经拉过的，行情页复用同一份缓存）。
            if (jobs.none { it.sym == t.sym && it.tf == t.tf }) jobs.add(t)
        }
        if (jobs.isEmpty()) return
        val seq = ++distSeq
        // 登记本轮在飞清单（行情页靠它避免开第二口）：每轮重建，旧轮即便还在飞也不算「这一轮在拉」。
        roundPending.clear()
        roundStarted.clear()
        //   键里带轮次 ⟹ 旧轮收尾时销的账只可能是它自己那笔。
        for (job in jobs) roundPending.add(roundKey(seq, job.sym, job.tf))
        val total = jobs.size
        val done = AtomicInteger(0)
        val staggerMs = if (jobs.size > 20) 600L else 300L
        for ((staggerIdx, job) in jobs.withIndex()) {
            // Keep each fetch independent; delay worker creation to preserve rate-limit spacing without sleeping threads.
            val s = job.sym
            val tf = job.tf
            val n = job.n
            if (job.asRow) pendingSyms.add(s)
            val startFetch = object : Runnable {
                override fun run() {
                    delayedDistStarts.remove(this)
                    // 「不可见」只挡画、不挡算：旧判据 seq != distSeq || hidden 会在自选页不可见时丢掉整轮，
                    // 于是行情页点「确认」或取数落地后，自选行只能回落「—/—无源」。
                    // 判据改为只有 destroyed 才整轮作废；net=false 走本地派生进缓存，net=true 是真实出网同样该跑。
                    if (seq != distSeq || destroyed) {
                        pendingSyms.remove(s)
                        // 这一笔被作废 ⟹ 还没开飞 ⟹ 摘账（等它的行情页自己顶上，别让它一直等一个不会来的轮）。
                        // 键带轮次 ⟹ 销的就是它自己那笔。
                        roundPending.remove(roundKey(seq, s, tf))
                        return
                    }
                    // 「取数中」只在真出网时出现：net=true 的这一笔马上要 acquire(refresh=true) 打源，此刻通知行情页；
                    // 缓存命中 / net=false 的本地派生不通知。这里已在 UI 线程的 startFetch 里、且在作废检查之后。
                    val fetchStarted = net && MktData.symType(s) != "unsupported"
                    val netFail = java.util.concurrent.atomic.AtomicBoolean(false)
                    if (fetchStarted) mkt.onUnifiedFetchStart(s, tf)
                    distExecutor.execute {
                    // 这一笔开飞了 ⟹ 记进 roundStarted。行情页靠它分「已经在取数（继续等）」与「还没轮到（等或自己顶上）」。
                    // 键带轮次 ⟹ 新一轮重新登记同一品种时不会被旧轮误销。
                    roundStarted.add(roundKey(seq, s, tf))
                    var r: DistR?
                    val k = FavDist.key(s, tf, n)
                    val shown = FavDist.cached(s, tf, n) ?: FavDist.lastOk(s, tf, n)
                    if (!net && bg && FavDist.doneOk(k) && shown != null) {
                        r = shown
                    } else {
                        try {
                            if (MktData.symType(s) == "unsupported") {
                                r = DistR(false, why = "—不支持")
                            } else if (net) {
                                // 只由集中式强制刷新路径拉取行情数据。
                                // 定时刷新也要拿盘中价（wantLive），否则美股 /historical 只回已完成交易日，自选表拿不到当天价。
                                // 这一轮是 app 唯一的出网轮次：行情页只读统一缓存，同一品种一轮只打一次 K 线 + 一次 /info。
                                // 成本：每品种每轮 ~1.2 KB /info，只影响报价不影响 K 线（该腿独立 try/catch）。
                                val bars = MktData.acquire(
                                    s, tf, refresh = true, wantLive = true, requestId = "fav:$seq"
                                )
                                if (bars.isEmpty()) netFail.set(true)
                                if (!job.asRow) {
                                    r = null
                                } else if (bars.isEmpty()) {
                                    // 不保存批次，避免把旧数据当成新值。
                                    r = DistR(false, why = "—无源")
                                } else {
                                    r = FavDist.recomputeFresh(s, tf, n)
                                }
                            } else {
                                // 只画已存的值：自选页是只读派生层。
                                r = FavDist.lightPx(s, tf, n)
                            }
                        } catch (e: Exception) {
                            if (fetchStarted) netFail.set(true)
                            android.util.Log.w("FavDist", "refresh failed sym=$s tf=$tf net=$net", e)
                            r = DistR(false, why = "—无源")
                        }
                    }
                    act.runOnUiThread {
                        // 旧刷新轮的结果也要清标记。
                        pendingSyms.remove(s)
                        // 销账：该品种|周期不再拉 ⟹ 行情页可自行兜底；键带轮次，只销自己那笔。
                        // 不销 ⟹ 「已开飞」记录永远留下 ⟹ 行情页以为轮子还在拉，白等 18s、屏空。
                        roundPending.remove(roundKey(seq, s, tf))
                        roundStarted.remove(roundKey(seq, s, tf))
                        // 分发交付放在早退之前：行情页读统一缓存，本轮落地的取数不挡掉，否则行情页永远等不到数据。
                        // 轮次作废只挡自选页画行，不挡写缓存。
                        if (s == mkt.curSym()) mkt.onUnifiedDataReady()
                        // 真出网没拿到数据：把「取数中」改标「未取到」，只认屏上这个品种+周期。
                        if (fetchStarted && netFail.get()) mkt.onUnifiedFetchFailed(s, tf)
                        if (seq != distSeq) return@runOnUiThread
                        if (hidden) return@runOnUiThread
                        if (!job.asRow) {
                            // 只拉不画的目标：不画行，只计数收尾。
                            if (done.incrementAndGet() == total) finishRefresh()
                            return@runOnUiThread
                        }
                        val disp = FavDist.display(s, tf, n, r)
                        updateDist(s, disp)
                        t112CallSrcRow()
                        if (done.incrementAndGet() == total) finishRefresh()
                    }
                }
            }
        }
            val delayMs = staggerIdx * staggerMs
            delayedDistStarts.add(startFetch)
            if (delayMs == 0L) startFetch.run() else handler.postDelayed(startFetch, delayMs)
        }
    }

    private fun finishRefresh() {
        repaint()
    }

    // 画已存的自选值；网络刷新由 MainActivity 统一调度。
    fun onShow() {
        hidden = false
        repaint()
    }

    /** 行情页落了新 K 线：① 丢掉该品种旧距离缓存；② 自选页正显示时按这一批重算那一行。
     *  net=false 走 lightPx 复用层，不发网络；不在自选页时也要重算（预热缓存，下次 onShow 命中新值）。 */
    fun onMarketChartReady(sym: String) {
        val u = MktData.canonicalSym(sym)
        if (u.isEmpty()) return
        FavDist.invalidateSymbol(u)
        refreshFavDist(only = setOf(u))
    }

    /** 行情页「跳过第一支撑」开关拨动：只按该品种新模式重算它这一行的距支撑。
     *  零网络：只读 FavDist.readOnly，绝不调 acquire(refresh=true)；只算一个品种，不碰其它行或 distSeq。
     *  模式各自缓存键，切回旧模式直接命中；用 skipSeq 只淘汰同一品种旧拨动结果（连拨认最后一次）。 */
    fun onSupSkipChanged(sym: String) {
        val s = MktData.canonicalSym(sym)
        if (s.isEmpty()) return
        if (FavStore.get(act).none { MktData.canonicalSym(it.s) == s }) return
        val seq = (skipSeq[s] ?: 0) + 1
        skipSeq[s] = seq
        val skip = SupSkip.current(s)
        val (tf, n) = mkt.distWin(s)
        android.util.Log.i("SupSkip", "recalc $s skip=$skip")
        distExecutor.execute {
            val r = try {
                FavDist.recomputeFresh(s, tf, n, skip)
            } catch (_: Exception) {
                null
            }
            act.runOnUiThread {
                if (skipSeq[s] != seq) return@runOnUiThread
                updateDist(s, FavDist.display(s, tf, n, r, skip))
                repaint()
            }
        }
    }

    // 离开自选页：停表清计时器，作废在途旧结果。
    fun onDestroy() {
        hidden = true
        destroyed = true
        MktSuggest.cancelPendingNameLookups()
        synchronized(delayedDistStarts) {
            delayedDistStarts.forEach { handler.removeCallbacks(it) }
            delayedDistStarts.clear()
        }
        distExecutor.queue.clear()
        distExecutor.shutdownNow()
        stepFill.shutdownNow()
        stepRetryAt.clear()
        pendingSyms.clear()
        roundPending.clear()
        roundStarted.clear()
    }

    fun onHide() {        hidden = true
        MktSuggest.cancelPendingNameLookups()
        val abortedGen = distSeq
        distSeq++
        // 整轮作废：没开飞的笔摘账让行情页自己顶上；已开飞的笔留着进统一缓存，行情页零网络继续等。
        // 只摘被作废那一轮的账（键带轮次），新轮同名账不被误摘。
        val genPrefix = abortedGen.toString() + "|"
        synchronized(roundPending) {
            val notStarted = roundPending.filter { it.startsWith(genPrefix) && !roundStarted.contains(it) }
            roundPending.removeAll(notStarted)
        }
        // t35：离开自选页清空「待取数」集合。否则离开页的 in-flight 回调早退，不再走到 pendingSyms.remove，
        // 留下一批永远显示「待取数」的行，下次进来也不消失。
        synchronized(delayedDistStarts) {
            delayedDistStarts.forEach { handler.removeCallbacks(it) }
            delayedDistStarts.clear()
        }
        distExecutor.queue.clear()
        distExecutor.purge()
        pendingSyms.clear()
        /* 补清搜索框（captain 授权）：原是清 retry 的收尾，现在不再需要（稿只清 FAVRetry）。 */
        searchInp.setText("")
    // t99 ②:5 秒重试环已删,这里原是清 retry 的收尾,现在不再需要(对齐稿 :1641 只清 FAVRetry)
    }

    // 列头三列结构一致：列名 + 等宽箭头槽；两态箭头统一三角（未选中 faint+▼，选中 ink+主色▲/▼）。
    // 三列同一字号（原 ratio 11sp 是迁就旧的 62dp 窄列）。
        // 三列同一字号(原 ratio 11sp 是为迁就旧的 62dp 窄列)。
    // 排序是两态：同列互换升降，换列一律从降序起（实现在 cycleSort）。
    private fun paintSortHead(b: Button, label: String, col: String) {
        val cur = FavStore.getSort(act)
        val active = cur.startsWith("$col:")
        val dir = cur.substringAfter(':', "off")
        val faint = act.attrColor("colorFaint")
        val ac = act.attrColor("colorPrimary")
        // 两列共用同一个方向字形，仅颜色区分活动列。
        val glyph = if (dir == "asc") "▲" else "▼"
        val labelColor = if (active) act.attrColor("colorInk") else faint
        val arrowColor = if (active) ac else faint
        val span = SpannableString("$label $glyph")
        val base = label.length + 1
        span.setSpan(ForegroundColorSpan(labelColor), 0, base, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (active) span.setSpan(StyleSpan(Typeface.BOLD), 0, base, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        span.setSpan(ForegroundColorSpan(arrowColor), base, base + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        b.text = span
        b.setTextColor(labelColor)
        b.textSize = TS(R.dimen.fs_note)
        // 表头三键一律 600（加粗不换字色，b.text 与箭头不变）；未选中 faint，选中 ink+主色箭头。
        b.setTypeface(tfSemi)
        /* 列头按钮的 contentDescription（稿四屏-自选页.html:266-271）：箭头是有意义的图形（字形 aria-hidden），
           语义由按钮文字给出 —— 「按{列名}排序」+ 选中态「，当前升序/降序」。b.text 里的箭头字形保留。 */
        b.contentDescription = "按" + label + "排序" +
            (if (active) "，当前" + (if (dir == "asc") "升序" else "降序") else "")
    }

    private fun paintSortHeads() {
        // 现役列头：距支撑 + 步长阈值，沿用两态升降。
        paintSortHead(sortDist, "距支撑", "dist")
        paintSortHead(sortStep, "步长阈值", "step")
    }

    // 稿§2 两态排序：同列升降互换，换列一律从降序起。无三态，无 ratio 特判（残留已删）。
    private fun cycleSort(col: String) {
        val cur = FavStore.getSort(act)
        val nx = if (cur.startsWith("$col:")) {
            if (cur.substringAfter(':') == "asc") "$col:desc" else "$col:asc"
        } else {
            "$col:desc"
        }
        FavStore.setSort(act, nx)
        paintSortHeads()
        repaint()
        // 点列头排序不拉取新数据：只重排已有行，不调 refreshFavDist（避免触发网络）。
    }


    // ---------- 候选层动效 ----------
    /** 候选层出现/消失时自选列表不能「闪」下去：用高度动画把布局变化摊平（复用插值器 + 220ms 时长）。
     *  动画对象是 sugScroll（box 是 wrap_content 父容器跟着长）；只给容器高度加过渡，「＋ ⇄ 已加入」不做动画（对照表 D11）。 */
    private val sugEaseOut by lazy {
        android.view.animation.AnimationUtils.loadInterpolator(act, R.interpolator.pg_ease_out)
    }
    private var sugAnim: android.animation.ValueAnimator? = null

    /** 动效时长跟随系统「动画程序时长缩放」：基准 220ms；scale=0 → 0L 直接落位，scale=0.5 → 110ms，scale=10 → 2200ms。 */
    private val sugDur: Long
        get() = try {
            val scale = android.provider.Settings.Global.getFloat(
                act.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            if (scale <= 0f) 0L else (220f * scale).toLong()
        } catch (_: Exception) { 220L }

    /** 取消在飞的动画并先清句柄再 cancel：否则旧动画的 onAnimationEnd 会把刚要展开的层抽走。 */
    private fun cancelSugAnim() {
        val old = sugAnim
        sugAnim = null
        old?.cancel()
    }

    /** 落一帧高度：动画每一帧与「零时长」路径都走这里。 */
    private fun applySugHeight(px: Int) {
        val lp = sugScroll.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(sugScroll.width, px)
        if (lp.height != px) {
            lp.height = px
            sugScroll.layoutParams = lp
        } else {
            sugScroll.requestLayout()
        }
    }

    /** 把候选行容器高度从 fromPx 动到 targetPx；fadeIn 时内容淡入并带 8dp 上移。重复调用取消上一段、从当前值续上。 */
    private fun animateSugHeight(fromPx: Int, targetPx: Int, fadeIn: Boolean) {
        cancelSugAnim()
        val d = sugDur
        if (d <= 0L || fromPx == targetPx) {
            applySugHeight(targetPx)
            if (fadeIn) { resultsBox.alpha = 1f; resultsBox.translationY = 0f }
            return
        }
        if (fadeIn) {
            resultsBox.animate().cancel()
            resultsBox.alpha = 0f
            resultsBox.translationY = dp(8f)
            resultsBox.animate().alpha(1f).translationY(0f)
                .setDuration(d).setInterpolator(sugEaseOut).start()
        }
        val a = android.animation.ValueAnimator.ofInt(fromPx, targetPx)
        sugAnim = a
        a.duration = d
        a.interpolator = sugEaseOut
        a.addUpdateListener { u -> applySugHeight(u.animatedValue as Int) }
        a.start()
    }

    private fun hideResults() {
        fsGen++
        fsRunnable?.let { handler.removeCallbacks(it) }
        // 收起也是摊平：动画跑到尾才置 GONE。
        if (sugBox.visibility != View.VISIBLE) { sugBox.visibility = View.GONE; return }
        val d = sugDur
        if (d <= 0L) { sugBox.visibility = View.GONE; return }
        resultsBox.animate().cancel()
        resultsBox.animate().alpha(0f).setDuration((d * 0.7f).toLong()).start()
        cancelSugAnim()
        val a = android.animation.ValueAnimator.ofInt(sugScroll.height, 0)
        sugAnim = a
        a.duration = d
        a.interpolator = sugEaseOut
        a.addUpdateListener { u -> applySugHeight(u.animatedValue as Int) }
        // 只有该段自己跑到尾才置 GONE：被新一轮取消时句柄已换，用 sugAnim===自身判据避免抽掉正要展开的层。
        a.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (sugAnim === animation && sugBox.visibility == View.VISIBLE) {
                    sugBox.visibility = View.GONE
                }
            }
        })
        a.start()
    }

    /** 返回键处理候选层：临时 UI，本该先关它而不是退出整个 App。
     *  收起候选层 + 收起软键盘 + 输入框去焦点；返回 true = 本次 back 已消费，上层不要 finish()。
     *  不主动清文本（与 Esc 的区别），保留用户可继续补充的候选语境。 */
    fun onBackPressedSug(): Boolean {
        if (sugBox.visibility != View.VISIBLE) return false
        hideResults()
        searchInp.clearFocus()
        act.hideKeyboard(searchInp)
        return true
    }

    private fun showResults(items: List<SugItem>, q: String) {
        // 候选列表改版三处：① 无匹配空态、② 行按状态建、③ 加自选回调。重绘前先记下滚动位置（重建 View 会丢掉 scrollY）。
        val keepScroll = sugScroll.scrollY
        resultsBox.removeAllViews()
        val mine = FavStore.get(act).map { it.s }.toSet()
        // 排序必须走 rankFav：原版以数据源原序建行，把「精确 > 前缀 > 包含」排序丢了。正解：把本次刚加入的 code 从已收藏集合扣掉再交给 rankFav——排序与「刚加入的行不消失」同时成立，无需第二套并回逻辑。mine 本身不扣：行态判定仍用真实已收藏集合。
        val show = MktSuggest.rankFav(items, q)
        // 已修正 A-1：rankFav 的过滤已按稿删除，IN_LIST 态在真机可达；已收藏项重新进 show，行态命中 it.s in mine，尾巴是「已在自选」中性内嵌 chip。
        // 「点＋后原地转已加入」不受影响（addedSinceOpen 区分 ADDED 与 IN_LIST）；无匹配空态只在 show.isEmpty() 时出现。
        // 无匹配：两行诚实空态，不放「直接添加」死行。
        if (show.isEmpty()) {
            val unsupported = MktData.symType(q) == "unsupported"
            resultsBox.addView(LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(sugEmptyPadH, sugEmptyPadTop, sugEmptyPadH, sugEmptyPadBottom)
                addView(TextView(act).apply {
                    text = if (unsupported) MktData.unsupportedText(q) else "无匹配"
                    textSize = TS(R.dimen.fs_title)
                    setTypeface(tfSemi)
                    setTextColor(act.attrColor(if (unsupported) "colorRed" else "colorSub"))
                })
                addView(TextView(act).apply {
                     text = if (unsupported) "该代码格式暂不支持；可搜 AAPL / TSLA / 000660 / BTCUSDT"
                           else "检查代码或中文名，或试试 AAPL / TSLA / PYPL"
                    textSize = TS(R.dimen.fs_note)
                    setTextColor(act.attrColor("colorFaint"))
                    setPadding(0, dimenPx(R.dimen.space_1), 0, 0)
                })
            })
        }
        // 行按状态建：候选行走 sugRow 三态，自选行走 submitRows/createRowShell。遍历必须是 rankFav 的结果（已排序），不是 items 原序。
        show.forEachIndexed { i, it ->
            val st = when {
                it.s in addedSinceOpen -> SugState.ADDED
                it.s in mine -> SugState.IN_LIST
                else -> SugState.ADDABLE
            }
            resultsBox.addView(
                sugRow(it, st, last = i == show.lastIndex,
                    go = {
                        hideResults()
                        onPick(it.s, MktSuggest.favName(it.s).ifEmpty { it.tag.ifEmpty { it.s } })
                    },
                    add = add@{
                        // 加自选回调：删掉 setText("") + hideResults()（那是「加成功没有可见反馈」的根因）。连点防护靠状态形变，不是计数器；重复写入一律挡住（FavStore.add 幂等）。
                        if (st != SugState.ADDABLE) return@add
                        if (FavStore.isFav(act, it.s)) return@add
                        FavStore.add(act, it.s, MktData.symType(it.s))
                        addedSinceOpen.add(it.s)
                        repaint()                 // 自选列表出现新行
                        showResults(items, q)     // 原位重绘：该行转「已加入」，输入与列表都保持
                    })
            )
        }
        // 内联展示：内容已在上面换好，直接量高度（最高 248dp），超了内部滚动。不再建 PopupWindow（抢焦点、收软键盘，真机照样掉）。
        // 宽度来源改 sugInnerWidth()：候选层离屏边 16dp、输入框 20dp，拿 searchInp.width 会让 sugScroll 窄 8dp。
        val w = sugInnerWidth()
        if (w <= 0) return
        sugScroll.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val h = minOf(sugScroll.measuredHeight, dp(248f).toInt())
        if (h <= 0) return
        val lp = sugScroll.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(w, h)
        lp.width = w
        lp.height = h
        sugScroll.layoutParams = lp
        if (sugScroll.parent == null) sugBox.addView(sugScroll)
        // 展开摊平：自选列表滑下去，不是闪下去。首次出现走「高度 0→h + 内容淡入」，已在屏上只补高度差、内容保持不透明。
        if (sugBox.visibility != View.VISIBLE) {
            applySugHeight(0)
            sugBox.visibility = View.VISIBLE
            animateSugHeight(0, h, fadeIn = true)
        } else {
            sugBox.visibility = View.VISIBLE
            resultsBox.animate().cancel()
            resultsBox.alpha = 1f
            resultsBox.translationY = 0f
            animateSugHeight(sugScroll.height, h, fadeIn = false)
        }
        // 原位重绘时把滚动位置还回去（点＋那一刻列表不该跳回顶部）。
        if (keepScroll > 0) sugScroll.post { sugScroll.scrollTo(0, keepScroll) }
    }

    private fun scheduleSearch() {
        fsRunnable?.let { handler.removeCallbacks(it) }
        val q = searchInp.text.toString().trim().uppercase(Locale.US)
        if (q.isEmpty()) {
            hideResults()
            return
        }
        val r = Runnable {
            val gen = ++fsGen
            // ① 本地即时：内置离线目录，零网络。
            val local = MktSuggest.favLocal(q)
            showResults(local, q)
            // ② 远端补充：美股或加密二选一（一次搜索只打一家）；三段并联全部删除（多源兜底链，本轮要消灭的东西）。
            Thread {
                val remote = MktSuggest.remote(q)
                if (gen != fsGen) return@Thread
                val all = MktSuggest.mergeCandidates(local, remote)
                act.runOnUiThread {
                    if (gen != fsGen) return@runOnUiThread
                    showResults(all, q)
                }
            }.start()
        }
        fsRunnable = r
        handler.postDelayed(r, 250)
    }

    init {
        paintSortHeads()
        // 两个现役列头各管自己的两态切换，互不牵连。
        sortDist.setOnClickListener { cycleSort("dist") }
        sortStep.setOnClickListener { cycleSort("step") }
        searchInp.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = scheduleSearch()
        })
        // 失焦 150ms 后收候选。内联化后判据最简：输入框没焦点才收（PopupWindow 时代需同时看浮层有没有焦点，现已不存）。
        searchInp.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                handler.postDelayed({
                    if (!searchInp.hasFocus()) hideResults()
                }, 150)
            }
        }
        searchInp.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                keyCode == KeyEvent.KEYCODE_ESCAPE
            ) {
                searchInp.setText("")
                hideResults()
                act.hideKeyboard(searchInp)
                true
            } else false
        }
        repaint()
    // 这里不再发起刷新：面板在 MainActivity.onCreate 里就被构造，进程一启动就打一轮违背了「只在进程内首次进入自选刷新一次」。
    // 首轮真抓已收进 onShow()；起在别的页时那一轮本来就不该打（28 品种 × 1~2 腿，白撞东财限流）。
    }

}
