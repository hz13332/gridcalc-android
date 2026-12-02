package cn.gridcalc.gridcalc

import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout

import android.widget.Switch
import android.widget.TextView
import java.util.Locale

// 自选页每行读该品种自己的窗口 gridcalc_win_v1[sym]（唯一真源）；无记录回落 ("M" to 20)，与 loadWin() 同口径。
// 点「确认」只刷刚确认那一个品种；mkLoad 从不读自选窗口（行情 K 线口径与自选距离无关）。

/** 支撑块空态文案唯一出处（spec §7.1 逐字）：MISS = 腰斩法未命中；SKIPPED = 开且 |B|==1 被自己跳过。 */
private const val SUP_EMPTY_MISS =
    "—无支撑 · 数据已到，但该周期算不出支撑位（腰斩法未命中）"
private const val SUP_EMPTY_SKIPPED =
    "—无支撑 · 已跳过第一支撑，其下已无支撑可显示"


class MktPanel(private val act: MainActivity, page: View) {

    private val symInp: EditText = page.findViewById(R.id.mkt_sym)
    // 根数唯一真源 = kVal（Int）；屏上 mkt_kval 只是 [renderK] 的渲染。
    private val kMinus: Button = page.findViewById(R.id.mkt_kminus)
    private val kPlus: Button = page.findViewById(R.id.mkt_kplus)
    private val kValT: TextView = page.findViewById(R.id.mkt_kval)

    /** 当前根数（未确认态）。初值 20，进页时由 [applyWinDefaults] 覆盖为本品种已确认值。 */
    private var kVal: Int = 20
    private val goBtn: Button = page.findViewById(R.id.mkt_go)
    // Q 季线 = 月线(klt=103) 三月合成（开=季首月开、高/低=三月极值、收=季末月收），不是拿月线冒充季线。
    // 年线 App 没有（无 tfY，MktData 无 "Y" 分支）。
    private val tfW: Button = page.findViewById(R.id.mkt_tf_w)
    private val tfM: Button = page.findViewById(R.id.mkt_tf_m)
    private val tfQ: Button = page.findViewById(R.id.mkt_tf_q)

    // 周期轨道 = 自绘药丸 [SegTrack]（LinearLayout 子类，单测契约不变）。
    private val tfRow: SegTrack = page.findViewById(R.id.mkt_tf_row)

    /** 首次 paintTf 不许有入场动画（用户没触发过动作）。 */
    private var tfPillPlaced = false
    private val status: TextView = page.findViewById(R.id.mkt_status)
    // OHLC/Vol 只删了显示层；MktInfo 的 o/h/l/c/vol 仍在用（K 线同一批数）。
    private val chg: TextView = page.findViewById(R.id.mkt_chg)
    private val venueT: TextView = page.findViewById(R.id.mkt_venue)
    private val timeT: TextView = page.findViewById(R.id.mkt_time)
    // 根数入口只有步进器与「确认」；数量滑杆与输入框已删。
    private val leg: TextView = page.findViewById(R.id.mkt_leg)
    // 支撑块取 MktView 算好的 info.supShow，与图上标签同一个数。
    private val supBlock: LinearLayout = page.findViewById(R.id.mkt_supblock)
    // 只有一条支撑线：第二支撑行（mkt_suprow2 / mkt_sup2）已退役。
    private val sup1: TextView = page.findViewById(R.id.mkt_sup1)
    // 跳过第一支撑三件套：mkt_sup_skip（开关真源）、mkt_sup_empty（仅"有解释"时可见）、mkt_suprow1（唯一数值行）。
    private val supSkipSw: Switch = page.findViewById(R.id.mkt_sup_skip)

    // syncingSkip：程序化写 isChecked 期间置 true，监听器首行 return（不写盘/不动画/不刷块/不回调）；仅 UI 线程。
    private var syncingSkip = false
    private val supEmpty: TextView = page.findViewById(R.id.mkt_sup_empty)
    private val supRow1: LinearLayout = page.findViewById(R.id.mkt_suprow1)
    // 最近一次渲染的显示序列（info.supShow，≤1 条）；无重绘时按新公式刷块可见性。
    private var lastShownSup: List<Double> = emptyList()
    /** 最近一次的空态归因（NONE/MISS/SKIPPED），与 [lastShownSup] 同刻写入。 */
    private var lastEmptyReason: SupSkip.Empty = SupSkip.Empty.NONE
    // 本轮现价（唯一口径：盘中→盘中报价，收盘→末根收盘）；图内选线、卡头、目标价比较三处同一个数。
    private var lastCurPx: Double = 0.0
    /** 本轮收盘价（[MktData.currentCloseOf]）；卡头现价回落时用它。 */
    private var curClose: Double = 0.0

    // 屏上现价的唯一写者：报价+收盘价 → 现价，同时喂图内选线 [MktView.curPx] 与卡头 ⟹ 三处同数。
    private fun applyCurrentPrice(quote: MktData.LiveQuote?, close: Double) {
        lastCurPx = MktData.currentPriceOf(quote, close)
        chart.curPx = lastCurPx
    }
    // 源状态行三件套。
    private val srcRow: LinearLayout = page.findViewById(R.id.mkt_srcrow)
    private val srcDot: TextView = page.findViewById(R.id.mkt_srcdot)
    private val srcMain: TextView = page.findViewById(R.id.mkt_srcmain)
    private val srcMore: TextView = page.findViewById(R.id.mkt_srcmore)
    private val legDetail: TextView = page.findViewById(R.id.mkt_legdetail)
    /** StateLine 成功态宿主（前导符号恒为默认档 ·）。 */
    private val stateline: TextView = page.findViewById(R.id.mkt_stateline)
    /** 前导符独立成段，与 stateline 文案分开设置。 */
    private val statelineLead: TextView = page.findViewById(R.id.mkt_stateline_lead)
    // mkt_stept / mkt_tgt 的 id 落在行容器上，文本写 _l/_v；改布局别动 id（多处 visibility 判据依赖）。
    private val stepT: LinearLayout = page.findViewById(R.id.mkt_stept)
    private val stepTL: TextView = page.findViewById(R.id.mkt_stept_l)
    private val stepTV: TextView = page.findViewById(R.id.mkt_stept_v)
    @Volatile var stepTv: Double = 0.0
    @Volatile private var stepSym: String = ""
    private val winBtn: Button = page.findViewById(R.id.mkt_win)  // 「确认」按钮。


    // 页标题不重复（底部 Tab 已有「行情」）；品种标识由 mkt_venue 承担。
    private val searchTx: TextView = page.findViewById(R.id.mkt_searchtx) // t252 稿 L527: 描边盒右侧的「搜索/收起」
    // 描边盒左侧品种名，值来自 symInp（品种唯一真源）。
    private val symName: TextView = page.findViewById(R.id.mkt_symname)

    // 价格块右上第三行「实时/收盘价 · 源名」：实时走 colorPrimary，收盘/未取到走 colorFaint。
    private val srcName: TextView = page.findViewById(R.id.mkt_srcname)
    private val price: TextView = page.findViewById(R.id.mkt_price)
    private val tgt: LinearLayout = page.findViewById(R.id.mkt_tgt)
    private val tgtL: TextView = page.findViewById(R.id.mkt_tgt_l)
    private val tgtV: TextView = page.findViewById(R.id.mkt_tgt_v)


    // 卡头带只留左侧读数；右侧缩放三键（zoomOut/In/Reset）已删。

    /** 卡头中段读数 = ks.size（实际画出来的根数，经 MktInfo.count 带回）。 */
    private val blkhM: TextView = page.findViewById(R.id.mkt_blkh_m)


    private val chart: MktView = page.findViewById(R.id.mkt_chart)
    private val favBtn: Button = page.findViewById(R.id.mkt_fav)
    private val dock: LinearLayout = page.findViewById(R.id.mkt_input_dock)
    private val searchBtn: View = page.findViewById(R.id.mkt_search)
    private val row2: LinearLayout = page.findViewById(R.id.mkt_row2)


    private val periodRow: LinearLayout = page.findViewById(R.id.mkt_period_row)



    // 自选变更(收藏/删除)时通知自选页重绘；由 MainActivity 接线。
    var onFavChanged: (() -> Unit)? = null
    // 点「确认」后只通知自选页刷刚确认那一个品种：窗口按品种存，其余行缓存照命中、零请求。
    var onDistCommitted: ((String) -> Unit)? = null

    // 一批落地到 MktData.LastChart 时通知自选页（只在 renderAgg 成功、put 之后；不新增请求）。
    var onChartReady: ((String) -> Unit)? = null

    // 已发布批次身份 sym|tf → 「整批根数@末根时间」；只有身份变了才算新一批。
    // 否则 onChartReady 每帧都发，自选↔行情互咬成无限环。
    private val publishedBatches = HashMap<String, String>()

    // 跳过开关拨动后按该品种通知自选页重算距离列（MainActivity → FavPanel）。
    // 本页不取数：只 invalidate 让 onDraw→onInfo 重算；自选侧同样零网络。
    var onSupSkipChanged: ((String) -> Unit)? = null

    // 稿§4 根数范围 KMIN=15/KMAX=100，越界 clamp。
    private val KMIN = 15
    private val KMAX = 100
    // 根数只由步进器改、只走「确认」提交 ⟹ 一次确认一次请求，不在击键/失焦时发。
    private var tf = "M"
    @Volatile private var reqSeq = 0
    // 屏上这批 K 线的请求批次代号。唯一写者：renderAgg 在 chart.setData 之前写（onDraw→onInfo 立刻读）。
    // 清空计算页的屏障 = 清空那一刻本值：代号 ≤ 屏障 ⟹ 拒（旧批次），更大 ⟹ 放行。本函数只读、不推进。
    private var shownSeq = 0

    // 「确认」后待联动分段吸筹的那一批代号（-1 = 无待办）；判据 shownSeq == 本值。
    // 一次性，消费即清：避免实时刷新反复覆盖用户手改的分段参数。
    private var pendingSegSeq = -1
    private var lastKs: List<KLine> = emptyList()

    // 屏上这批完整 K 线 + 身份，只给 [redrawForN] 用。
    // 根数是纯显示参数：改 n 只 takeLast 重画（零网络、不进取数闸、不推进 reqSeq、不动「取数中」）。
    private var lastAgg: Agg? = null
    private var lastAggMkt = ""
    private var lastAggSym = ""
    private var lastAggTf = ""

    private var lastMkt = ""
    private var lastType = ""
    @Volatile private var lastSym = ""



    // 统一轮落地后的分发入口：只读统一缓存重画，不发任何请求。
    // 缓存里没这个键（本轮拉失败）⟹ 屏上保持原样并照实标旧，不自己再拉。
    fun onUnifiedDataReady() {
        val su = lastSym
        if (su.isEmpty()) return
        val ck = MktData.MktCache.key(su, tf, MktData.FETCH_N)
        if (MktData.MktCache.getSnapshot(ck) == null) return
        mkLoad(forceRefresh = false, allowSelfRefresh = false)
    }

    // 统一轮真出网前打点：只标屏上这个 品种+周期；缓存命中/net=false 路径不调这里。
    fun onUnifiedFetchStart(sym: String, tfName: String) {
        act.runOnUiThread {
            if (lastSym.isNotEmpty() && sym == lastSym && tfName == tf) t2MarkStale()
        }
    }

    /** 统一轮真出网但没拿到数据 ⟹ 把「取数中」改标成「未取到」（同样只认屏上这个键）。 */
    fun onUnifiedFetchFailed(sym: String, tfName: String) {
        act.runOnUiThread {
            if (lastSym.isNotEmpty() && sym == lastSym && tfName == tf) t2MarkStale(failed = true)
        }
    }

    // 统一轮给行情页的目标 = 屏上这一品种 + 屏上这个周期，不是已确认窗口。
    fun unifiedTarget(): MktTarget? {
        val su = lastSym
        if (su.isEmpty()) return null
        return MktTarget(su, tf, curN(), asRow = false)
    }

    // 统一轮对某 品种+周期 的状态：0 不管 / 1 已开飞 / 2 已登记未开飞。
    // 这是「出网口归属」的唯一判据：统一轮在拉 ⟹ 本页等它，不开第二口。
    var unifiedStateProvider: ((String, String) -> Int)? = null

    // 等统一轮：每 [unifiedWaitStepMs] 问一次状态，状态 1/2 ⟹ 继续等（会落到统一缓存）。
    // 状态 0 ⟹ 立刻交代：缓存有就重画，没有就自己取一次；等满 [unifiedWaitMaxTicks] 拍也只留这条兜底。
    private val unifiedWaitHandler = Handler(Looper.getMainLooper())
    private var unifiedWaitKey = ""
    private var unifiedWaitTicks = 0
    private var unifiedWaitBypass = false
    private val unifiedWaitRunnable = Runnable { onUnifiedWaitTick() }

    /** 等一轮的步长（毫秒）。 */
    private val unifiedWaitStepMs = 300L

    /** 最多再等几拍（步长 × 次数 = 最长等待）。 */
    private val unifiedWaitMaxTicks = 60

    /** 挂起自己的取数，等统一轮交付。 */
    private fun deferToUnified(sym: String, tfName: String, seq: Int) {
        unifiedWaitKey = sym + "|" + tfName
        unifiedWaitTicks = 0
        unifiedWaitHandler.removeCallbacks(unifiedWaitRunnable)
        unifiedWaitHandler.postDelayed(unifiedWaitRunnable, unifiedWaitStepMs)
        android.util.Log.i("MktFeed", "等统一轮: $sym tf=$tfName")
        finishLoad(seq)
    }

    /** 每一拍：轮子还管我 ⟹ 继续等；不管我了 ⟹ 立刻交代（重画 or 自己取）。 */
    private fun onUnifiedWaitTick() {
        val key = unifiedWaitKey
        if (key.isEmpty()) return
        val sym = key.substringBefore('|')
        val tfName = key.substringAfter('|')
        // 用户已经换了品种/周期 ⟹ 这笔等待作废（新的 mkLoad 会自己判）。
        if (sym != lastSym || tfName != tf) {
            unifiedWaitKey = ""
            return
        }
        val st = unifiedStateProvider?.invoke(sym, tfName) ?: 0
        if (st > 0 && unifiedWaitTicks < unifiedWaitMaxTicks) {
            unifiedWaitTicks++
            unifiedWaitHandler.postDelayed(unifiedWaitRunnable, unifiedWaitStepMs)
            return
        }
        // 这一轮不管这一笔了 ⟹ 交代到了（落地 / 失败 / 被中止都走这里）。
        unifiedWaitKey = ""
        // 缓存键用取数键（[MktData.fetchKeyOf]）：屏上是 XAUUSD、缓存落 GC=F。
        val ck = MktData.MktCache.key(MktData.fetchKeyOf(sym), tfName, MktData.FETCH_N)
        val has = MktData.MktCache.getSnapshot(ck) != null
        // 已在取时不再开第二口：判据问 MktData.inFlightFor，不问本页 requestInFlight。
        // 后者会被留底渲染的收尾复位，那一刻后台线程还在取 ⟹ 会并发打两次同一份数据。
        val inflight = MktData.inFlightFor(sym, tfName)
        android.util.Log.i("MktFeed", "等统一轮交代: $sym tf=$tfName has=$has inflight=$inflight")
        // bypass：这一笔已经问过统一轮了，别再挂起（否则会无限等下去）。
        unifiedWaitBypass = true
        try {
            when {
                // 统一缓存里有 ⟹ 按缓存重画（零网络）。
                has -> mkLoad(forceRefresh = false, allowSelfRefresh = false)
                // 已经在取 ⟹ 什么都不做：那一口落地时会自己重画（本页走 renderStock，统一轮走 onUnifiedDataReady）。
                inflight -> android.util.Log.i("MktFeed", "等统一轮交代: $sym 已在取，不开第二口")
                // 缓存也没有、也没人在取 ⟹ 自己取一次（页面不许空着）。
                else -> mkLoad()
            }
        } finally {
            unifiedWaitBypass = false
        }
    }
    // 「自选主动进入」标记，语义见 [setSym]；消费后立即清零。

    /** 离开时没有已确认的本地批次 ⟹ true，由 attach 闸消费。 */
    private var needsConfirmedReload = false
    /** 本地回放期间抑制附加的阈值请求。 */
    private var localReplay = false
    /** 当前历史加载器的身份；跨 Tab 脱离/回来时保持。 */
    private var requestInFlight = false
    private var inFlightSeq = 0
    private var inFlightTf = ""
    private var inFlightN = 0

    private fun finishLoad(seq: Int) {
        if (seq != reqSeq) return
        if (seq == inFlightSeq) requestInFlight = false
    }

    // ---------- 品种联想下拉 ----------
    private val sugHandler = Handler(Looper.getMainLooper())
    private var sugRunnable: Runnable? = null
    private var sugSeq = 0
    private var sugItems: List<SugItem> = emptyList()
    private var sugSel = -1

    private fun dp(v: Float): Float = act.resources.displayMetrics.density * v

    // 展开后是竖向候选列表（一行一条：代码 + 名称），盒子由 page_mkt.xml 的 mkt_input_dock 承担。
    // 用真实联想结果（MktSuggest），只截断显示条数，内容与顺序不改。
    private val SUG_MAX = 8
    // 元素必须是 ViewGroup：paintSugSel 要读 childCount/getChildAt。
    private val sugRows = ArrayList<ViewGroup>()

    private fun clearSugRows() {
        for (v in sugRows) dock.removeView(v)
        sugRows.clear()
    }

    private fun showSug(items: List<SugItem>, seq: Int) {
        if (seq != sugSeq) return
        clearSugRows()
        if (items.isEmpty()) {
            hideSug()
            return
        }
        sugItems = items
        sugSel = -1
        val shown = items.take(SUG_MAX)
        val p13 = dp(12.4f).toInt()
        for ((i, sug) in shown.withIndex()) {
            val last = i == shown.size - 1
            val row = LinearLayout(act)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.setPadding(p13, p13, p13, p13)          // 稿 L535 padding 13
            // 稿 L535 borderBottom：前面的行有、末行没有（盒子已描边，末行再画会多一道）。
            if (!last) row.setBackgroundResource(R.drawable.fav_row_line)
            row.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            val symTv = TextView(act)
            symTv.text = sug.s
            symTv.textSize = t102sp(act, R.dimen.fs_title)        // 稿 L536 T.title
            symTv.setTypeface(null, android.graphics.Typeface.BOLD)   // 稿 L536 600
            symTv.setTextColor(act.attrColor("colorInk"))
            symTv.maxLines = 1
            val nameTv = TextView(act)
            nameTv.text = sug.tag
            nameTv.textSize = t102sp(act, R.dimen.fs_note)        // 稿 L537 T.note
            nameTv.setTextColor(act.attrColor("colorSub"))
            nameTv.maxLines = 1
            nameTv.ellipsize = android.text.TextUtils.TruncateAt.END
            nameTv.layoutParams = LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(10f).toInt()                   // 稿 L535 gap 10
            }
            row.addView(symTv)
            row.addView(nameTv)
            row.setOnClickListener { pickSug(sug) }
            dock.addView(row)
            sugRows.add(row)
        }
    }

    private fun hideSug() {
        // 防重弹：查看/回车/选词后旧异步回包一律丢弃。
        sugSeq++
        sugRunnable?.let { sugHandler.removeCallbacks(it) }
        clearSugRows()
    }

    // 选中行（DPAD 上下键）：底 = colorAccentFill，字 colorOnPrimary（5.87:1 / 4.80:1，过 AA）。
    private fun paintSugSel() {
        for (i in sugRows.indices) {
            val v = sugRows[i]
            val on = i == sugSel
            v.setBackgroundResource(
                if (on) R.drawable.btn_primary
                else if (i == sugRows.size - 1) android.R.color.transparent
                else R.drawable.fav_row_line)
            for (j in 0 until v.childCount) {
                val tv = v.getChildAt(j) as? TextView ?: continue
                tv.setTextColor(act.attrColor(
                    if (on) "colorOnPrimary" else if (j == 0) "colorInk" else "colorSub"))
            }
        }
    }

    private fun pickSug(it: SugItem) {
        symInp.setText(it.s)
        symInp.setSelection(it.s.length)
        paintStar()
        hideSug()
        mkLoad()
    }

    // ---------- 自选收藏 ----------
    fun paintStar() {
        val s = MktData.canonicalSym(symInp.text.toString())
        favBtn.text = if (s.isNotEmpty() && FavStore.isFav(act, s)) "★" else "☆"
    }

    private fun toggleFav() {
        val s = MktData.canonicalSym(symInp.text.toString())
        if (s.isEmpty()) return
        if (FavStore.isFav(act, s)) FavStore.remove(act, s)
        else FavStore.add(act, s, MktData.symType(s))
        paintStar()
        onFavChanged?.invoke()
    }

    // 记录字段取屏上现价（[lastCurPx]），与卡头同一个数。
    fun curSym(): String = lastSym

    // 已发出的最大请求批次代号（只读，计算页清空时取屏障）。
    // 屏障 = 清空那一刻本值；代号 ≤ 屏障 ⟹ 拒（旧批次），更大 ⟹ 放行。本函数不推进、不解阻。
    fun reqSeqNow(): Int = reqSeq

    /** UI-thread identity gate for a loader's immutable symbol/sequence snapshot. */
    private fun loadCurrent(loadSym: String, loadSeq: Int): Boolean =
        loadSeq == reqSeq &&
            MktData.canonicalSym(symInp.text.toString()) == loadSym &&
            lastSym == loadSym


fun setSym(s: String) {

        // The explicit favourite-entry mkLoad owns this re-entry; avoid a duplicate attach reload.
        needsConfirmedReload = false
        val canonical = MktData.canonicalSym(s)
        symInp.setText(canonical)
        symInp.setSelection(canonical.length)
        paintStar()
        // 记住上次看的品种：不记则每次冷启动 symInp 为空，「启动时刷新」永不触发。
        persistLastSym(canonical)
    }

    // ④ 行情屏最后看过的品种：SP "gridcalc" 的 "mkt_last_sym"，字面量须与 MainActivity 的 prefs() 逐字相等。
    // 用途只剩「启动时刷新」与按品种的步长阈值。
    private fun persistLastSym(s: String) {
        val canonical = MktData.canonicalSym(s)
        if (canonical.isEmpty()) return
        try { act.getSharedPreferences("gridcalc", android.content.Context.MODE_PRIVATE)
            .edit().putString("mkt_last_sym", canonical).apply() } catch (_: Exception) {}
    }

    /** ④ 启动时取回上次看的品种；没有就返回空串（首次安装）。 */
    fun lastSymPersisted(): String = try {
        MktData.canonicalSym(act.getSharedPreferences("gridcalc", android.content.Context.MODE_PRIVATE)
            .getString("mkt_last_sym", "") ?: "")
    } catch (_: Exception) { "" }

    // 遗留键 gridcalc_win_confirmed_sym 零读方：不迁移、不新增写入；gridcalc_win_v1 仍是唯一真源。

    // 当前周期（状态行/文案用；自选页的窗口另读 distWin）。
    fun curTf(): String = tf

    // 稿§4 根数：15≤n≤100（KMIN/KMAX），越界 clamp 不报错；值恒为步进器里的 kVal。
    fun curN(): Int = kVal.coerceIn(KMIN, KMAX)

    // 原始值恒等于 [kVal]；这层间接留给 [t106SyncKCount] 判 raw < KMIN 上红。
    private fun rawN(): Int? = kVal

    // 自选页「距支撑」用的该品种自己的窗口：读 gridcalc_win_v1[sym]，无记录/非法回落 ("M" to 20)。
    // 纯读、无副作用、不发请求（调用点都在 FavPanel）。
    fun distWin(sym: String): Pair<String, Int> = loadWinOrNull(sym) ?: ("M" to 20)

    // 确认才落盘；离开行情页丢弃未确认值；换品种各显各的默认。
    private val winPref
        get() = act.getSharedPreferences("gridcalc_win_v1",
            android.content.Context.MODE_PRIVATE)

    // 读该品种已确认窗口；无记录 / 周期非 W·M·Q / 根数非整数 → null（不猜不造，回落交给调用方）。
    private fun loadWinOrNull(sym: String): Pair<String, Int>? {
        val canonical = MktData.canonicalSym(sym)
        if (canonical.isEmpty()) return null
        try {
            var keyUsed = canonical
            var raw = winPref.getString(canonical, null)
            // 两条记录都在时以 canonical 为准；旧别名只读并即时迁移，此后只写一个键。
            if (raw.isNullOrEmpty() && canonical == "NG00Y") {
                for (legacy in MktData.NATGAS_ALIASES) {
                    val legacyRaw = winPref.getString(legacy, null)
                    if (!legacyRaw.isNullOrEmpty()) {
                        raw = legacyRaw
                        keyUsed = legacy
                        break
                    }
                }
                if (!raw.isNullOrEmpty()) {
                    winPref.edit().putString(canonical, raw).remove(keyUsed).apply()
                }
            }
            if (!raw.isNullOrEmpty()) {
                val p = raw.split("|")
                val wtf = p[0]
                val nv = p.getOrNull(1)?.toIntOrNull()
                if ((wtf == "W" || wtf == "M" || wtf == "Q") && nv != null) {
                    return wtf to nv.coerceIn(KMIN, KMAX)
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun loadWin(): Pair<String, Int> =
        loadWinOrNull(lastSym) ?: ("M" to 20) // 未确认过:初始默认20(稿§4示例)

    private fun saveWin() {
        val canonical = MktData.canonicalSym(lastSym)
        if (canonical.isEmpty()) return
        try {
            val e = winPref.edit().putString(canonical, tf + "|" + curN())
            if (canonical == "NG00Y") {
                for (legacy in MktData.NATGAS_ALIASES) e.remove(legacy)
            }
            e.apply()
        } catch (_: Exception) {
        }
    }

    // 换品种载入默认:周期按钮与根数步进器同源显示该品种已确认值
    private fun applyWinDefaults() {
        val (wtf, wn) = loadWin()
        tf = wtf
        paintTf()
        setKVal(wn)
    }

    // 步进器：值只在 KMIN..KMAX 内游走，到边界禁用对应键（不静默 clamp）；单击 ±1，长按 320ms 后每 60ms 连发。
    // 每次变化只更新读数与按键态，不自动发请求 —— 提交仍走「确认」。
    private fun setKVal(n: Int) {
        val v = n.coerceIn(KMIN, KMAX)
        if (v == kVal) return
        kVal = v
        renderK()
        scheduleKApply()
    }

    // 根数变化后 400ms 内连续点击只发一次：图立即按新根数重画，盘上仍不写（不确认就不存）。
    private val kApplyHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // 先就地重画（纯显示参数、零网络）；屏上还没有这一批时才退回 [mkLoad] 真取。
    private val kApplyRunnable = Runnable {
        if (lastSym.isNotEmpty() && !redrawForN()) mkLoad()
    }

    private fun scheduleKApply() {
        kApplyHandler.removeCallbacks(kApplyRunnable)
        kApplyHandler.postDelayed(kApplyRunnable, 400)
    }

    // 按新根数就地重画屏上这一批（零网络、不换批次代号）；false = 没有可用批次，调用方走 [mkLoad]。
    // 画完把「取数中 / 未取到」标注照原样顶回去：重画用的是同一批旧数据，撤标注就是骗人。
    private fun redrawForN(): Boolean {
        val ag = lastAgg ?: return false
        if (lastAggSym != lastSym || lastAggTf != tf) return false
        // 与 renderAgg 开头同一道身份闸（品种输入、批次代号）；不成立就交给 mkLoad。
        if (!loadCurrent(lastAggSym, reqSeq)) return false
        val staleBefore = t2Stale
        // 纯显示重画不碰目标价那条腿（它可能出网）：根数变了不改变机构目标价。
        renderAgg(ag, lastAggMkt, reqSeq, lastAggSym, lastAggTf, allowAuxRequests = false)
        if (staleBefore != 0 && t2Stale == 0) t2MarkStale(staleBefore == 2)
        return true
    }

    private fun stepK(dir: Int) = setKVal(kVal + dir)

    private fun renderK() {
        kValT.text = kVal.toString()
        kMinus.isEnabled = kVal > KMIN
        kPlus.isEnabled = kVal < KMAX
        val ink = act.attrColor("colorInk")
        val faint = act.attrColor("colorFaint")
        kMinus.setTextColor(if (kMinus.isEnabled) ink else faint)
        kPlus.setTextColor(if (kPlus.isEnabled) ink else faint)
        t106SyncKCount()
    }

    /** 按下：缩到 .94 + 320ms 后开始连发；抬手：回弹并把「是否已连发」折算成一次单击。 */
    private fun wireStepButton(b: Button, dir: Int) {
        val ui = android.os.Handler(android.os.Looper.getMainLooper())
        var held: Boolean
        var repeated = false
        var tick: Runnable? = null
        fun stop() {
            tick?.let { ui.removeCallbacks(it) }
            tick = null
        }
        // 无障碍/键盘激活走 performClick（触屏路径由下面的 onTouch 自己处理，不会重复计数）
        b.setOnClickListener { stepK(dir) }
        b.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    held = true
                    repeated = false
                    v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start()
                    val r = object : Runnable {
                        override fun run() {
                            if (!held) return
                            repeated = true
                            stepK(dir)
                            if (kVal != if (dir > 0) KMAX else KMIN) ui.postDelayed(this, 60)
                        }
                    }
                    tick = r
                    ui.postDelayed(r, 320)
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    held = false
                    stop()
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                    if (e.actionMasked == android.view.MotionEvent.ACTION_UP && !repeated) stepK(dir)
                }
            }
            true
        }
    }


    // 离开行情页（返回/切 Tab，由 showTab 钩）：还原成上次确认过的值 ⟹ 不确认就不存。
    // 「自动存」与「确认键」互斥：要回自动存得把这里改回 saveWin() 并隐藏按钮，两处成对。
    private fun replayConfirmedBatch(): Boolean {
        if (lastSym.isEmpty()) return false
        val loadTf = tf
        val loadSym = lastSym
        val loadSeq = reqSeq
        val type = lastType
        val loadKey = when (type) {
            "gold", "silver", "cmdty" -> MktData.fetchKeyOf(loadSym)
            else -> loadSym
        }
        val ck = MktData.MktCache.key(loadKey, loadTf, MktData.FETCH_N)
        var fromSaved = false
        val vs = MktData.MktCache.get(ck) ?: MktData.MktSave.saved(ck)?.also { fromSaved = true }
            ?: return false
        if (fromSaved) {
            t2SrcSaved = true
            t2SrcSavedAgeMs = MktData.MktSave.savedAgeMs(ck)
        } else {
            t2SrcFresh()
        }
        localReplay = true
        try {
            when (type) {
                "stock", "kr" ->
                    renderAgg(
                        MktData.aggregate(listOf(MktData.pickStockWinner(vs))),
                        lastMkt, loadSeq, loadSym, loadTf, allowAuxRequests = false)
                else ->
                    renderAgg(
                        MktData.aggregate(vs),
                        lastMkt, loadSeq, loadSym, loadTf, allowAuxRequests = false)
            }
        } finally {
            localReplay = false
        }
        return t2ShownTf == MktData.tfName(loadTf) && lastKs.isNotEmpty()
    }

    fun onLeave() {
        if (lastSym.isEmpty()) return
        val (confirmedTf, confirmedN) = loadWin()
        val cleanWindow = tf == confirmedTf &&
            kVal == confirmedN
        val confirmedRequestInFlight = cleanWindow && requestInFlight &&
            inFlightSeq == reqSeq && inFlightTf == confirmedTf && inFlightN == confirmedN
        val screenAlreadyConfirmed = cleanWindow &&
            t2ShownTf == MktData.tfName(confirmedTf) && t2ShownCount == confirmedN
        // 干净的已确认请求可能在页面脱离后跑完：留住它的代号，避免重入时重复取数。
        if (confirmedRequestInFlight || screenAlreadyConfirmed) {
            applyWinDefaults()
            lastTf = tf
            needsConfirmedReload = false
            return
        }
        // 控件脏了或屏上过期 ⟹ 作废旧代号，本地回放已确认窗口，回放不成则重入时补一次 mkLoad。
        reqSeq++
        requestInFlight = false
        applyWinDefaults()
        lastTf = tf
        needsConfirmedReload = !replayConfirmedBatch()
    }

    // 「确认」= 显式确认 + 立即生效：点一下直接落盘，不弹对话框（系统 AlertDialog 与本 App 语汇脱节）。
    private fun toggleWinPop() {
        val n = curN()
        val tfName = MktData.tfName(tf)
        // 稿§4：确认才把(周期+根数)写成该品种已确认默认；输入框归一到 clamp 值
        setKVal(n)
        // 落盘只有这一处 saveWin() → gridcalc_win_v1[lastSym]（唯一真源）。
        saveWin()
        // 确认那一刻正在看的就是这个品种，「上次看的品种」补记一次（供启动刷新与按品种阈值）。
        persistLastSym(lastSym)
        // 带上刚确认的品种：只有它的 key 会变 ⟹ 自选只刷那一行；lastSym 为空时接收方跳过。
        onDistCommitted?.invoke(lastSym)
        // 确认语义 =「存盘 **且** 按新窗口重画」；lastSym 为空时没有可画的东西，不刷。
        if (lastSym.isNotEmpty()) {
            mkLoad()
            // mkLoad 已把 reqSeq 加一 ⟹ 记下这一批，等它上屏时联动分段吸筹。
            pendingSegSeq = reqSeqNow()
        }
        android.widget.Toast.makeText(act, "已保存：$tfName · $n 根",
            android.widget.Toast.LENGTH_SHORT).show()
    }

    // 控制行收口：不分配宽度（宽度全在 XML 声明），运行期写 lp.width 会覆盖 wrap_content。
    // 留着因为 init 的 post 与 MktPeriodLayoutTest 的 bridge 仍调用它；它守着「确认键永远可点」。
    private fun syncGrid() {
        // A measured row must never leave the action as a zero-width/disabled child.
        winBtn.isEnabled = true
        winBtn.isClickable = true
    }

    // 回车/查看:下拉开着且有选中行→用选中项,否则按输入框文字直接加载
    private fun pickOrLoad() {
        // 有没有候选读 sugRows 即可；行收干净后即便 sugSel 留着旧值，也按输入框文字直接加载。
        if (sugRows.isNotEmpty() && sugSel >= 0 && sugSel < sugItems.size) {
            pickSug(sugItems[sugSel])
        } else {
            hideSug()
            mkLoad()
        }
    }

    private fun scheduleSug() {
        sugRunnable?.let { sugHandler.removeCallbacks(it) }
        val q = MktData.canonicalSym(symInp.text.toString())
        if (q.isEmpty()) {
            hideSug()
            return
        }
        val r = Runnable {
            val seq = ++sugSeq
            val local = MktSuggest.local(q)
            showSug(local, seq)
            // 不支持的格式在这里就说清且不发远端请求（MktSuggest.remote 对 unsupported 本就是空）。
            if (MktData.symType(q) == "unsupported") {
                paintUnsupported(q)
                return@Runnable
            }
            Thread {
                val remote = MktSuggest.remote(q)
                if (seq != sugSeq) return@Thread
                val merged = MktSuggest.sortTop(
                    MktSuggest.mergeCandidates(local, remote))
                act.runOnUiThread { showSug(merged, seq) }
            }.start()
        }
        sugRunnable = r
        sugHandler.postDelayed(r, 300)
    }

    init {
        MktSuggest.attach(act)
        MktData.MktSave.attach(act) // 落盘留底需要 applicationContext(稿:1353-1355)
        MktData.LiveStore.attach(act) // 2026-11-26 报价留底(同上,只多一个 SharedPreferences 文件)
        // 不要再调 paintCardSlices()：按稿去卡片化后它已下线。

        paintTf()
        // 两个入口共用 t110OpenDock()。
        searchBtn.setOnClickListener { t110OpenDock() }
        searchTx.setOnClickListener { t110OpenDock() }
        goBtn.setOnClickListener { pickOrLoad() }
        favBtn.setOnClickListener { toggleFav() }
        paintStar()
        // 确认按钮：点一下落盘并按新窗口重画（几何由 XML 决定）。
        winBtn.setOnClickListener { toggleWinPop() }
        row2.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncGrid() }
        row2.post { syncGrid() }
        periodRow.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (lastSym.isEmpty()) return
                // 进来时与已确认窗口比对（周期+根数），不一致就重载一次；比对用屏上真实身份（t2ShownTf/t2ShownCount）。
                val (ctf, cn) = loadWin()
                val mismatch = t2ShownTf != MktData.tfName(ctf) || t2ShownCount != cn
                // 这道闸还要看数据新不新：进场只走 showTab，不发请求。
                // 屏上这批超过 MktCache.ttlMs ⟹ 重载一次（缓存新鲜则零请求，过期则先画留底再后台取）。
                val stale = t2ShownAgeNow() > MktData.MktCache.ttlMs
                if (!needsConfirmedReload && !mismatch && !stale) return
                needsConfirmedReload = false
                // 别在这里无条件 t2MarkStale()：缓存新鲜时零网络回放也会顶着「取数中」；打点交给 mkLoad 内部。
                mkLoad()
            }
            override fun onViewDetachedFromWindow(v: View) = Unit
        })
        // 缩放三键与 OHLC 表头排序的接线随控件一并删除，不留空接线。
        val done = { v: View, after: () -> Unit ->
            act.hideKeyboard(v)
            after()
        }
        symInp.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                done(v) { pickOrLoad() }
                true
            } else false
        }
        // 上下键移动选中(物理键盘/DPAD),回车沿用pickOrLoad
        symInp.setOnKeyListener { _, keyCode, event ->
            val open = sugRows.isNotEmpty() && sugItems.isNotEmpty()
            if (event.action == KeyEvent.ACTION_DOWN && open &&
                (keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                    keyCode == KeyEvent.KEYCODE_DPAD_UP)
            ) {
                sugSel = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                    minOf(minOf(sugItems.size, SUG_MAX) - 1, sugSel + 1)
                } else {
                    maxOf(0, sugSel - 1)
                }
                paintSugSel()
                true
            } else if (event.action == KeyEvent.ACTION_DOWN &&
                keyCode == KeyEvent.KEYCODE_ENTER
            ) {
                pickOrLoad()
                true
            } else false
        }
        symInp.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                scheduleSug()
                paintStar()
                // 描边盒左侧品种名跟 symInp 同步即可（它是品种唯一真源），无需另建监听器。
                val t = symInp.text?.toString()?.trim().orEmpty()
                symName.text = if (t.isEmpty()) "—" else t
            }
        })
        // 步进器没有 IME 路径，提交仍走「确认」。
        t106SyncKCount()
        wireStepButton(kMinus, -1)
        wireStepButton(kPlus, +1)
        renderK()
        val tfClick = { t: String ->
            tf = t
            paintTf()
            if (symInp.text.toString().trim().isNotEmpty()) mkLoad()
        }
        tfW.setOnClickListener { tfClick("W") }
        tfM.setOnClickListener { tfClick("M") }
        tfQ.setOnClickListener { tfClick("Q") }
        chart.onInfo = { info ->
            // 空态归因只在这里算一次：SKIPPED 仅当「开 && |B| == 1」；|B| == 0 一律 MISS。
            val reason = SupSkip.emptyState(
                info.supShow.size, info.supBelowCount, chart.skipFirstSup)
            // t106 ④ 涨跌额 / ⑥ 交易所·时点(原 t106PaintOhlc,OHLC+Vol 删除后改名)
            t106PaintMeta(info, reason)
            // 稿 renderMK(764):supShow(现价之下支撑)→ 联动爆仓价（分段吸筹页读它）
            val sup = info.supShow
            // 带上批次代号 [shownSeq]（onDraw 会重绘也会再来）与步长阈值 [stepTv]：爆仓价 = 支撑 × (1 − 阈值 × 3)。
            act.linkLiqLine(sup, stepTv)
            // 确认后的这一批上屏时把支撑线联动进分段吸筹（一次性；只有一条支撑线）。
            if (shownSeq == pendingSegSeq) {
                pendingSegSeq = -1
                act.linkSegFromMarket(sup)
            }
            // 本屏没有任何图例说明条（K 线下方也不补）。
            // 状态行不再上屏（布局 GONE 说了算），但文案照写。
            statelineLead.text = "·"   // 稿 L291 默认档
            // 必须用字符串模板："· " + Int 在 Kotlin 没有重载，改掉会编译不过。
            // count = 画出来的根数（vp.ks.size），不是取到的根数；源只回 20 根时照实写 20 根。
            stateline.text = "${info.count} 根${MktData.tfName(curTf())}已更新"
            stateline.setTextColor(act.attrColor("colorFaint"))
            if (info.legRow.isNotEmpty()) {
                leg.visibility = View.VISIBLE
                leg.text = info.legRow
            } else {
                leg.visibility = View.GONE
            }
            // 数据已到但本周期算不出支撑 ⟹ 与「源不可达/无此品种/根数不足」并列的独立状态，各有文案。
            // 按 reason 选常量（spec §7.2 单一判据）；这里只写不可见的 stateline，可见那句在支撑块内。
            if (sup.isEmpty()) mkStatus(
                if (reason == SupSkip.Empty.SKIPPED) SUP_EMPTY_SKIPPED else SUP_EMPTY_MISS, false)
            t102PaintSourceRow(info.count)
            t103PaintStepT(MktData.canonicalSym(symInp.text?.toString() ?: ""))
            // 这里只能收 mkt_status，不能走 mkStatus("")：后者会连 stateline 一起收掉（它正装着成功态那行）。
            status.visibility = View.GONE
        }

        // 跳过第一支撑：真源 = SP mkt_skip_sup1_<canonicalSym>；顺序固定：同步初值 → 挂监听 → 首帧门 → 刷块。
        // 拨动不取数：只写当前品种 + 更新绘制入参 + invalidate；自选由 onSupSkipChanged(sym) 零网络重算。
        syncSkipForSymbol(lastSymPersisted())
        supSkipSw.setOnCheckedChangeListener { _, checked ->
            if (syncingSkip) return@setOnCheckedChangeListener
            val sym = MktData.canonicalSym(lastSym)
            if (sym.isEmpty()) {
                // 还没载入品种（屏上无主）：内置回 false，不落盘、不回调、不动画。
                syncingSkip = true
                try { supSkipSw.isChecked = false } finally { syncingSkip = false }
                return@setOnCheckedChangeListener
            }
            SupSkip.set(act, sym, checked)                 // 只写该品种的键
            act.animateSwitchTrack(supSkipSw, checked)     // R2：轨道颜色过渡（180ms/pgEaseOut，单一实现）
            chart.skipFirstSup = checked
            // 不依赖重绘：先按最近一次渲染结果把块/空态/可见性刷到位（含数据未到时的首帧口径）。
            refreshSupBlock()
            // 有数据时：下一帧 onDraw 用新模式重算 supShow，经 onInfo 刷新线与支撑块与爆仓价联动。
            chart.invalidate()
            onSupSkipChanged?.invoke(sym)                  // 带品种：自选只重算这一行
        }
        // R2 首帧门：冷启动/恢复态不播轨道过渡（否则恢复的开态会演一遍「灰→蓝」）。
        supSkipSw.post { act.prepareSwitchTrack(supSkipSw) }
        refreshSupBlock()
    }


    // 按品种把开关与绘制入参同步到 [sym] 的存值；调用点只有 init 与每次 mkLoad。
    // 边界：只写 isChecked（守卫内）与 chart.skipFirstSup；不写盘、不动画、不刷块、不 invalidate、不回调。
    private fun syncSkipForSymbol(sym: String) {
        val on = SupSkip.current(sym)
        syncingSkip = true
        try {
            supSkipSw.isChecked = on
        } finally {
            syncingSkip = false
        }
        chart.skipFirstSup = on
    }

    // 卡片分片体系与手动拆股 UI 已下线：不改稿就别把卡面/分片加回来。

    /** 卡头中段读数 = 实际画出来的根数（MktInfo.count）。 */
    private fun paintBlkh(n: Int) {
        val t = MktData.tfName(tf) + " · " + n + " 根"
        // 值相同就不写：本函数在 onInfo 里每帧调用（拖十字光标也调）。
        if (blkhM.text.toString() != t) blkhM.text = t
    }

    // 源状态行：只读 MktData.legsOf(curSym())，不改取数逻辑、不加定时器。
    // 红线只表示跌 ⟹ 异常用空心环、正常用实心点（形状编码，色盲与暗光都可用）。
    private fun t118Ago(at: Long): String {
        if (at <= 0L) return ""
        val d = (System.currentTimeMillis() - at).coerceAtLeast(0L) / 1000
        return when {
            d < 60 -> "${d} 秒前"
            d < 3600 -> "${d / 60} 分钟前"
            else -> "${d / 3600} 小时前"
        }
    }


    // 换品种即刻清空整块行情区：否则取数失败/走留底时上一品种的画面原样留着，只有小标签变。
    // chart 也必须清，否则 VPVR 分布会跟着换品种留在图上。
private fun clearForNewSymbol() {
        clearQuoteBlock(clearSource = true)
        // 「实时」标记按品种存，换品种必须一起清掉，否则新品种挂上别人的源名。
        try { MktData.clearLiveQuote(lastSym) } catch (_: Throwable) {}
        // 屏上这批的周期也一起清：清掉后 t2MarkStale 才不会为不存在的批次打标注。
        t2ShownTf = ""
        t2ShownAt = 0L
        t2ShownCount = 0
        t2ShownSaved = false
        t2SrcSaved = false
        t2ShownAgeMs = 0L
        t2SrcSavedAgeMs = 0L
        t2Snap = null
        t2Stale = 0
        // 换品种时现价也要复位：留着就是上一个品种的价。
        lastCurPx = 0.0
    }

    // 切周期失败 = 保留旧数据但明确标注（不清空）：整块必须能被读成「非本周期」。
    // 标注位 = mkt_srcname（全屏唯一恒可见的 mkt_* 文本位）。t2Stale：0 正常 / 1 取数中 / 2 失败。
    private var lastTf = ""
    // 本轮请求的周期（只用于判切没切周期）；不代表屏上是什么。
    // 要「屏上那个周期」请读 [t2ShownTf]。混用会把标注写反。
    private var t2ShownTf = ""
    /** 屏上这批行情是**什么时候**画上去的（毫秒）；失败态要拿它算「多久之前」。 */
    private var t2ShownAt = 0L
    /** 屏上这批行情画出来的根数。撤标注时重画源名要用它（别拿 0 去重画，那会打成「未取到」）。 */
    private var t2ShownCount = 0
    // 屏上这批是不是落盘留底画的：MktSave.saved 只认同周期 ⟹ 留底不能说成「上一周期」。
    // 留底写「上次取到的（X）数据」，真跨周期才写「上一周期（X）数据」。
    private var t2ShownSaved = false
    // 本轮渲染的数据来源（true = 落盘留底）；每轮开头由 [t2SrcReset] 复位。
    private var t2SrcSaved = false
    // 屏上这份数据的真实年龄（毫秒，只有留底路径有值）；说「多久之前」用它，不用画上屏那刻。
    private var t2ShownAgeMs = 0L
    /** **本轮渲染**的数据年龄（毫秒）；只有留底路径会置位。见 [t2ShownAgeMs]。 */
    private var t2SrcSavedAgeMs = 0L
    // 本轮渲染读一次的那份报价快照：价/涨跌/源名三处共用，避免同屏不同源。
    private var t2Snap: MktData.LiveQuote? = null
    /** 见上方三态说明。 */
    private var t2Stale = 0


    // 屏上这批数据真实日期的 MM/dd（给「收盘价 · 源名 · <日期>」）。
    // K 线的 t 是桶起点：UTC 里推到桶内最后一天再按 UTC 显示，否则退一天；取不到返回空串，不编。
    private fun t2DataDate(): String {
        val t = lastKs.lastOrNull()?.t ?: return ""
        if (t <= 0L) return ""
        // 必须先在 UTC 里还原再换显示：桶起点按 UTC 定（月桶 1 号），按 GMT-4 直接格式化会退一天。
        // 推法：日/周 +6 天，月 +1 个月，季 +3 个月，再 -1 天取桶末。
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val cal = java.util.Calendar.getInstance(utc)
        cal.timeInMillis = t
        when (t2ShownTf) {
            "月线" -> cal.add(java.util.Calendar.MONTH, 1)
            "季线" -> cal.add(java.util.Calendar.MONTH, 3)
            "周线" -> cal.add(java.util.Calendar.DAY_OF_MONTH, 6)
        }
        cal.add(java.util.Calendar.DAY_OF_MONTH, -1)   // 桶的**最后一天**（月/季桶的起点是 1 号）
        // 这里必须按 UTC 格式化：cal 已在 UTC 里推到「桶内最后一天 00:00Z」，换 GMT-4 会再退一天。
        val f = java.text.SimpleDateFormat("MM/dd", Locale.US)
        f.timeZone = utc
        return f.format(cal.time)
    }

    // 同源断言：屏上价格须等于本轮快照的 price（只查 realtime 支，反解已上屏的文本）。
    // 只 Log.w，不抛不拦渲染 —— 当可观测信号用。
    private fun t2AssertSameSource() {
        val q = t2Snap ?: return
        if (!q.realtime) return
        val shown = price.text?.toString()?.replace(",", "")?.toDoubleOrNull() ?: return
        if (kotlin.math.abs(shown - q.price) > 0.005) {
            android.util.Log.w("MktQuote", "同源断言不成立: 屏上=" + price.text +
                " 快照=" + q.price + " ts=" + q.tradeTs + " sym=" + lastSym)
        }
    }

    // 源名行给的是这个价的时刻，不是本轮取数的时刻：标签不许替数据说「我很新」。
    // Tencent A/H 只标来源与 K 线日期，不冒充实时价；其它盘中/24h 源按命中腿口径。
    private fun t2PriceLabel(vendor: String, legsAt: Long): String {
        val q = t2Snap
        if (vendor == "Tencent") return cnTencentLabel()
        if (vendor == "Nasdaq") {
            val src = q?.source?.takeIf { it.isNotEmpty() } ?: vendor
            if (q != null && q.realtime) {
                val ck = MktData.liveClock(q.tradeTs)
                return src + (if (ck.isEmpty()) "" else " · " + ck)
            }
            val d = q?.tradeDay?.takeIf { it.isNotEmpty() } ?: t2LastDailyDate().takeIf { it.isNotEmpty() } ?: t2DataDate()
            if (d.isEmpty()) return src
            // 落盘恢复的那份可能是上次已知成交 ⟹ 有成交时刻就照实印时刻，不印「收盘」。
            val ck = if (q != null && !q.fresh()) MktData.liveClock(q.tradeTs) else ""
            return src + " · " + d + (if (ck.isEmpty()) " 收盘" else " " + ck)
        }
         return t2AgeLabel(vendor, t118Ago(legsAt))
    }

    /** 已补取过日线的品种（一次性；阈值来自留底时靠它补日期）。 */
    private val cnWarm = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * 港股/A 股源名。腾讯日线**含当日盘中桶**（交易时段内末根就是今天）⟹ 盘中按取数时刻说「N 分钟前」（同韩股口径），
     * 其余情况说「MM/dd 收盘」。没有实时报价接口，别把「收盘」写到还在动的桶上。
     */
    private fun cnTencentLabel(): String {
        val sym = curSym()
        val rec = MktData.cnDailyOf(sym)
        if (rec == null) { warmCnDaily(sym); return "Tencent · K线" }   // 本进程还没取过日线：先不编日期
        return MktData.cnSourceLabel(rec.t, System.currentTimeMillis(), cnPhase(MktData.symType(sym)), t2Ago(rec.at))
    }

    /** 阈值走留底、图停在月线时本进程没取过日线 ⟹ 补一次（同一取数口），到了重画源名行。 */
    private fun warmCnDaily(sym: String) {
        if (sym.isEmpty() || !cnWarm.add(sym)) return
        Thread {
            val ok = runCatching { MktData.stepCloses(sym) }.getOrNull() != null
            if (!ok) cnWarm.remove(sym)   // 失败允许下次再试
            act.runOnUiThread {
                if (curSym() == sym && t2ShownCount > 0) t102PaintSourceRow(t2ShownCount)
            }
        }.start()
    }

    /** 最近一个交易日的收盘价日期（UTC, MM/dd）；无则空串。 */
    private fun t2LastDailyDate(): String {
        val d = MktData.lastDailyOf(curSym()) ?: return ""
        val f = java.text.SimpleDateFormat("MM/dd", Locale.US)
        f.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return f.format(java.util.Date(d.t))
    }

    private fun t2AgeLabel(vendor: String, age: String): String =
        if (age.isEmpty()) vendor else "$vendor · $age"

    /** 「3 分钟前 / 2 小时前 / 刚刚」——只说得出事实的粒度，不编。 */
    private fun t2Ago(ms: Long): String {
        val d = System.currentTimeMillis() - ms
        if (ms <= 0L || d < 0L) return "刚刚"
        return when {
            d < 60_000L -> "刚刚"
            d < 3_600_000L -> "${d / 60_000} 分钟前"
            d < 86_400_000L -> "${d / 3_600_000} 小时前"
            else -> "${d / 86_400_000} 天前"
        }
    }

    // 标注文案「上一周期（周线）数据 · 3 分钟前」：周期在前，截断也读得出。
    // 「多久之前」必须说数据本身的年龄：真取数用上屏时刻，留底用 MktSave.savedAgeMs。
    private fun t2OldNote(): String {
        val nm = t2ShownTf
        val age = if (t2ShownSaved) {
            // 留底：说数据的真实年龄（savedAgeMs 是 MktSave 记的落盘时间，读出来不是编的）
            if (t2ShownAgeMs > 0L) " · " + t2AgoOfAge(t2ShownAgeMs) else ""
        } else if (t2ShownAt > 0L) {
            " · " + t2Ago(t2ShownAt)
        } else ""
        if (nm.isEmpty()) return "屏上为旧数据" + age
        // 留底 = 同一周期（MktSave.saved 只认同周期）⟹ 不能说成「上一周期」。
        return if (t2ShownSaved) "上次取到的（" + nm + "）数据" + age
        else "上一周期（" + nm + "）数据" + age
    }

    /** 把**已过去的毫秒数**说成人话（与 [t2Ago] 同一粒度，只是入参是年龄而不是时刻）。 */
    private fun t2AgoOfAge(ageMs: Long): String {
        if (ageMs <= 0L) return "刚刚"
        return when {
            ageMs < 60_000L -> "刚刚"
            ageMs < 3_600_000L -> "${ageMs / 60_000} 分钟前"
            ageMs < 86_400_000L -> "${ageMs / 3_600_000} 小时前"
            else -> "${ageMs / 86_400_000} 天前"
        }
    }

    // 屏上这批数据的当前年龄：真取数从上屏那刻起算；留底 = 数据真实年龄 + 已摆多久。
    // 从没画过数据 ⟹ 记作无穷大 ⟹ 判过期 ⟹ 重入时重取。
    private fun t2ShownAgeNow(): Long {
        if (t2ShownAt <= 0L) return Long.MAX_VALUE
        val onScreenMs = (System.currentTimeMillis() - t2ShownAt).coerceAtLeast(0L)
        if (!t2ShownSaved) return onScreenMs
        val base = if (t2ShownAgeMs > 0L) t2ShownAgeMs else 0L
        return if (base > Long.MAX_VALUE - onScreenMs) Long.MAX_VALUE else base + onScreenMs
    }

    // 每轮开头复位「本轮数据来源」与年龄标记，否则上一轮的留底会把这轮真取数说成「上次取到的」。
    private fun t2SrcReset() {
        t2SrcSaved = false
        t2SrcSavedAgeMs = 0L
    }

    /** A fresh network result supersedes an earlier same-cycle disk fallback. */
    private fun t2SrcFresh() {
        t2SrcSaved = false
        t2SrcSavedAgeMs = 0L
    }

    /** 取数中 / 失败：把「屏上是上一个周期的数据」写进唯一可见的那一行。 */
    private fun t2MarkStale(failed: Boolean = false) {
        // 空屏不许沉默：屏上有数据写「上一周期（X）数据 · N 分钟前」，没有就写「未取到/取数中」（不带周期名）。
        // t2Stale 先无条件置位，成功那轮再由 t2ClearStale 撤掉。
        t2Stale = if (failed) 2 else 1
        t102PaintSourceRow(0)
    }

    /** 取数成功：屏上已经是本周期的了，标注必须撤掉（否则又变成新的骗人）。 */
    private fun t2ClearStale() {
        if (t2Stale == 0) return
        t2Stale = 0
        // ⚠ 用**屏上实际的根数**重画，不能用 0 —— 那会走到 `t123PaintNoData()`（写成「未取到」）
        t102PaintSourceRow(t2ShownCount)
    }

    /** 清空价格、身份、步长、目标价、支撑和图；失败记录 warning 但不抛异常。 */
    private fun clearQuoteBlock(clearSource: Boolean) {
        try {
            price.text = "—"
            chg.text = ""
            // 清除身份、时点和步长状态，避免换品种后沿用上一品种的残留。
            venueT.text = ""
            timeT.text = ""
            stepTv = 0.0
            stepSym = ""
            stepT.visibility = View.GONE
            if (clearSource) {
                srcName.text = ""
                srcName.setTextColor(act.attrColor("colorFaint"))
            }
            tgt.visibility = View.GONE
            tgtL.text = ""
            tgtV.text = ""
            sup1.text = ""
            // 第二支撑行整体退役 ⟹ 只清第一行（唯一支撑位）。
            lastShownSup = emptyList()
            lastEmptyReason = SupSkip.Empty.NONE
            supRow1.visibility = View.GONE
            supEmpty.visibility = View.GONE
            supEmpty.text = ""
            refreshSupBlock()
            chart.clear()
            // 图已清空，卡头根数同步归零，避免显示上一品种的数据。
            paintBlkh(0)
        } catch (e: Throwable) {
            // 清屏失败保持可观测但非致命，避免换品种时崩溃。
            android.util.Log.w("MktUI", "clearQuoteBlock 失败（屏上可能有残留）", e)
        }
    }

    // 源名兜底日期 = LastDaily.t（UTC 0 点，必须按 UTC 格式化，否则退一天）。

    // 无数据态：源状态行打空心点 + 「暂无可用源」，价格块右上写「未取到」。
    // 失败原因只写这里（mkt_srcname 是全屏唯一恒可见的 mkt_* 文本位），不动布局。
    private fun t123PaintNoData() {
        // 源状态行已按用户裁定不上屏：这里只写文案/圆点，不改可见性（否则会顶回布局的 GONE）。
        srcDot.setBackgroundResource(R.drawable.srcdot_off)
        srcMain.text = "暂无可用源"
        srcMore.text = if (legDetail.visibility == View.VISIBLE) "收起" else "展开"
        // 价格块右上那行也要跟着说「未取到」，不许留上一轮的「实时 · 源名」。
        srcName.text = "未取到"
        srcName.setTextColor(act.attrColor("colorFaint"))
    }

    // 不支持的代码格式要有可见文案：写全屏唯一可见的 mkt_srcname，颜色按错误档。
    // 文案唯一来源是 [MktData.unsupportedText]，不另写措辞。
    private fun paintUnsupported(su: String) {
        val msg = MktData.unsupportedText(su)
        srcName.text = msg
        srcName.setTextColor(act.attrColor("colorRed"))
        srcDot.setBackgroundResource(R.drawable.srcdot_off)
        srcMain.text = msg
        mkStatus(msg, true)
    }

    // ⚠ 比 Drawable **内容**必须用 constantState（`==` 比的是引用）。

    // 逐腿明细是每腿一个独立行（gap 10 / padding 11px 16px 11px 32px / 每行 borderTop 1px）。
    // 硬约束：mkt_legdetail 的 id 与控件类型（TextView）都不许换；禁止「预插行」（dispatchDraw 崩溃）。


    /** 「多久之前」的自刷 token：见 [t102PaintSourceRow] 末尾。 */
    private var srcAgeTick = 0

    private fun t102PaintSourceRow(count: Int) {
        // 按当前品种取腿：全局 lastLegs 不分品种，会把上一个品种的腿显示出来。
        val legs = MktData.legsOf(curSym())
        val legsAt = MktData.legsAtOf(curSym())   // 同批记账：不是当前品种的时刻一律 0
        // 这段必须排在所有早退之前：失败态要保留旧数据 + 标注，早退会把这句一并吞掉。
        if (t2Stale != 0) {
            // ⚠ t10（评审 N1）：屏上**没有**数据时不带周期名（屏上什么都没有，没有"哪个周期"可说）
            srcName.text = if (t2ShownTf.isEmpty()) {
                if (t2Stale == 1) "取数中" else "未取到"
            } else {
                (if (t2Stale == 1) "取数中，" else "未取到 · ") + t2OldNote()
            }
            // 灰档：这句说的是"屏上的东西不是本周期的"，不是"数据是新的"
            srcName.setTextColor(act.attrColor("colorFaint"))
            return
        }
        // 一根都没有时不许打实心点、不许留空文案（圆点/文案会停在布局默认值上）。
        if (count <= 0 || legs.isEmpty()) { t123PaintNoData(); return }
        // 美股「实时」必须由数据挣来：本次同时拿到 /info 当日实时报价才写「实时」，否则写「收盘价 · 源名 · <日期>」。
        // 报价只从本轮快照 [t2Snap] 读一次，不另读 liveQuoteOf（两次读之间会过期 ⟹ 同屏不同源）。
        val hitVendor = legs.firstOrNull { it.hit }?.let { MktData.vendorName(it.name) }
        val lq = t2Snap
        // t2Snap 只有 Nasdaq /info 报价；Tencent A/H 是历史 qfq 日线 ⟹ 不许自称实时。
        srcName.text = when {
            // 有命中腿：按**命中的那条腿**报源名，再按该市场的口径定「实时 / 收盘价」
            hitVendor != null -> t2PriceLabel(hitVendor, legsAt)
            // 这一支也必须读同一份 t2Snap 定口径：realtime ⟹「实时 · Nasdaq · 成交时刻」，否则「收盘价 · 源名 · 日期」。
            // 源名取本品种真实腿链（MktData.legNames）；拿不到才写「未取到」，不编源名。
            else -> {
                val nm = runCatching { MktData.legNames(curSym()).firstOrNull() }.getOrNull()
                // 同一口径：这里也必须走 [t2PriceLabel]，否则会把收盘价标成「Nasdaq · N 秒前」。
                if (nm.isNullOrEmpty()) "未取到" else t2PriceLabel(nm, legsAt)
            }
        }
        // 颜色按数据是否真实时判（Nasdaq 只认真实报价快照；Tencent A/H 的 K 线不是实时报价）。
        val liveNow = when (MktData.symType(curSym())) {
            "stock" -> lq?.realtime == true
            "ashare", "hk" -> false
            else -> hitVendor != null
        }

        srcName.setTextColor(act.attrColor(if (liveNow) "colorPrimary" else "colorFaint"))
        // 屏上价格与这份快照必须同源（回归断言）。
        t2AssertSameSource()
        // 这一行只说用户需要知道的事：数据从哪来、有多新、多少根；竞速内部状态不上屏。
        val hitLegs = legs.filter { it.hit }
        val hitName = hitLegs.firstOrNull()?.name
        if (hitName != null) {
            srcDot.setBackgroundResource(R.drawable.srcdot_on)
            srcMain.text = MktData.vendorName(hitName) + " · " + count + " 根 · " +
                t118Ago(legsAt)
        } else if (legsAt > 0L) {
            // 没取到但有留底 —— 如实说"这是上次的",不点任何源名
            srcDot.setBackgroundResource(R.drawable.srcdot_off)
            srcMain.text = "显示上次的数据 · " + count + " 根 · " + t118Ago(legsAt)
        } else if (legs.isNotEmpty()) {
            // 留底确实有数据，但旧格式没保存产生时刻：不要显示「0 秒前」或「暂无源」。
            srcDot.setBackgroundResource(R.drawable.srcdot_off)
            srcMain.text = "显示上次的数据 · " + count + " 根 · 时间未知"
        } else {
            srcDot.setBackgroundResource(R.drawable.srcdot_off)
            srcMain.text = "暂无可用源"
        }
        srcMore.text = if (legDetail.visibility == View.VISIBLE) "收起" else "展开"
        // 相对时间必须自己走：这一行只在取数/回填时重画，靠 token 定时刷新。
        val tick = ++srcAgeTick
        srcName.postDelayed({
            if (tick == srcAgeTick && srcName.isShown) t102PaintSourceRow(t2ShownCount)
        }, 30_000L)

    }

    /** 「搜索」文字入口与图标共用同一套展开/收起切换逻辑。 */
    private fun t110OpenDock() {
        if (dock.visibility == View.VISIBLE) {
            // ── 收起这一支 ──
            dock.visibility = View.GONE
            // 稿 L527: 文案随展开态切换, 不是永远「搜索」。
            searchTx.text = "搜索"
            val imm2 = act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                    as? android.view.inputmethod.InputMethodManager
            imm2?.hideSoftInputFromWindow(symInp.windowToken, 0)
            return
        }
        dock.visibility = View.VISIBLE
        searchTx.text = "收起"
        symInp.requestFocus()
        symInp.post {
            val imm = act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                    as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(symInp, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }


    /** 任何品种算得出就显示「步长阈值 X%」，算不出显示原因。 */
    private var stepInFlight = false

    /** 步长阈值异步到货后补一次「爆仓价」联动：爆仓价 = 支撑价 × (1 − 阈值 × 3)，阈值晚于首帧就漏算。 */
    private fun relinkLiqLine() {
        val sup = lastShownSup
        if (sup.isEmpty()) return
        act.linkLiqLine(sup, stepTv)
    }

    private fun t103PaintStepT(sym: String) {
        if (localReplay) return
        // 稿:1188 —— 换品种先清零,防旧品种阈值参与新区间
        if (stepSym != sym) { stepSym = sym; stepTv = 0.0; stepT.visibility = View.GONE }
        // 同品种阈值已拿到且在屏上 ⟹ 不再重复取（省掉每次重绘一次的异步 + 主线程回调）。
        if (stepTv > 0.0 && stepT.visibility == View.VISIBLE) return
        if (stepInFlight) return
        stepInFlight = true
        MktData.stepThresholdAsync(sym) { r ->
            // 回调在后台线程（MktData 起的是 Thread），碰 View 会抛 CalledFromWrongThreadException ⟹ 整段切主线程。
            act.runOnUiThread {
                stepInFlight = false
                if (stepSym != sym) return@runOnUiThread   // 异步回来时品种已换
                val t = r.v
                val why = r.why
                val wantOn = t != null && t > 0
                // ⚠ 幂等闸必须把 why 算进去：值没变但要显示原因时不能被挡掉（原因走下面的 else-if 支）。
                if (wantOn) {
                    stepTv = t!!
                    stepTL.text = "步长阈值"
                    stepTV.text = MktData.mkFmt(t * 100.0) + "%"
                    stepTV.setTextColor(act.attrColor("colorInk"))
                    // ⚠ 上一次可能走的是「原因」分支（把标签染成灰了）⟹ 正常值回来时必须把标签色复位。
                    stepTL.setTextColor(act.attrColor("colorSub"))
                    stepT.visibility = View.VISIBLE
                    // 爆仓价 = 支撑价 × (1 − 步长阈值 × 3) ⟹ 阈值异步到货后必须补一次联动，否则要等下次刷新才出现。
                    relinkLiqLine()
                    // 阈值取的就是 500 根日线 ⟹ 它到货时源名行的「Tencent · MM/dd」才有值，补画一次别等下次刷新。
                    if (t2Stale == 0 && t2ShownCount > 0) t102PaintSourceRow(t2ShownCount)
                } else if (why.isNotEmpty()) {
                    // 没算出来时把原因显示出来：屏上要能分清「正在取 / 网络不通 / 日线不够」。
                    stepTv = 0.0

                    // 原因是一整句话（如「日线不够」），不是数值 ⟹ 放左侧标签位、右侧数值位清空（行高由标签撑）。
                    stepTL.text = "步长阈值 " + why
                    stepTV.text = ""
                    stepTL.setTextColor(android.content.res.ColorStateList.valueOf(0xFF9AA0A6.toInt()))
                    stepT.visibility = View.VISIBLE
                } else {
                    stepTv = 0.0

                    stepT.visibility = View.GONE
                }

            }
        }
    }


    private fun paintTf() {
        // 稿 L261 逐字：未选段字色 colorSub（第二档墨色）、字重 600/400，且每次都重设（不依赖 XML 初值）。
        val ink = act.attrColor("colorInk")
        val ink2 = act.attrColor("colorSub")
        // 选中段 = 抬起药丸（seg_sel = colorSurfaceRaised），不是主色实底 ⟹ 字色必须 colorInk（18.32:1 / 13.4:1）。
        // 沿用 colorOnPrimary 白字压白药丸 = 1.00:1 完全不可读；on-accent 只留给真正的主色实底（mkt_go、paintSugSel）。
        // 按压反馈 = 缩放（SegTrack.attachPress 0.97）+ 字色，故不需要独立的 pressed ColorStateList。
        // 选中药丸是同一个对象在三个位置间移动（字色 150ms / 位移 180ms），首次绘制不动画。
        val idx = when (tf) { "W" -> 0; "Q" -> 2; else -> 1 }
        val dark = (act.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        // 药丸配色 + 阴影：浅色有 elev-1（自绘，模器也能看见），深色无（稿 --elev-1: none）。
        tfRow.setPillColors(
            pill = act.attrColor("colorSurfaceRaised"),
            shadow = 0x1A101828,          // rgba(16,24,40,~.10) ≈ 稿 elev-1 合成值
            withShadow = !dark,
        )
        tfRow.attachPress(listOf(tfW, tfM, tfQ))
        tfRow.moveTo(idx, animate = tfPillPlaced)
        tfRow.animateTextColors(listOf(tfW, tfM, tfQ), idx, ink, ink2)
        tfPillPlaced = true
    }

    // 源状态行一直显示（有值/无源/拉取中），只有文本为空才收起；颜色：err 中性墨、非 err 决策色，涨跌红只留给价格。
    // 写死文案只在「腿都投了、都没成」（msg==null / 含「都没有该品种数据」/ 含「都不可达」）时用；认不出来的 message 原样透传。
    // 耦合规则：韩股那句点名的源必须与 MktData.stockLegs 的 kr 分支一致 —— 源名一律从腿链现取，别写死。
    private fun t210FailText(msg: String?, sym: String? = null): String {
        val su = sym?.let { MktData.canonicalSym(it) }
        val isKr = su != null && MktData.symType(su) == "kr"
        // 「真的两腿皆无」：msg==null，或 MktData 报的是前两类（都投了、都失败/都空）
        val bothTried = msg == null || msg.contains("都没有该品种数据") || msg.contains("都不可达")
        return when {
            // 第三类（限流冷却中，已跳过）优先透传：那一笔压根没投，说成「两腿皆无」会误导排查。
            msg != null && msg.contains("限流冷却中") -> msg
            // 韩股那句（稿 L517）只在「腿都投了、都没成」时用；源名与腿数从 MktData.legNames 现取（单腿就说单腿）。
            isKr && bothTried -> {
                val names = MktData.legNames(su ?: "")
                "韩股：" + names.joinToString(" · ") +
                    (if (names.size > 1) " 两腿皆无" else " 单腿皆无") + " → 本品种无源"
            }
            msg == null -> "行情拉取失败(网络或品种名不对)"
            msg.contains("都没有该品种数据") -> "无此品种 · 源正常但没有这个代码，请检查拼写"
            msg.contains("都不可达") -> {
                // 缓存时刻按本品种取（legsAtOf）：不匹配 at=0，只说「均不可达」，不带时刻（宁可少说，不说错）。
                val at = MktData.legsAtOf(sym ?: curSym())
                if (at > 0L) "各行情源均不可达 · 展示 " + hhmm(at) + " 缓存数据（" + t118Ago(at) + "）"
                else "各行情源均不可达"
            }
            else -> msg
        }
    }

    private fun hhmm(at: Long): String {
        val c = java.util.Calendar.getInstance()
        c.timeInMillis = at
        return String.format(Locale.US, "%02d:%02d:%02d", c.get(java.util.Calendar.HOUR_OF_DAY),
            c.get(java.util.Calendar.MINUTE), c.get(java.util.Calendar.SECOND))
    }

    private fun mkStatus(t: String, err: Boolean) {
        // 走 mkStatus 就进入七态里的非成功档，成功态那行要让位（否则两套真相同屏）。
        // 七态全写在页底 stateline；mkt_status 零外部引用，留着不用。
        if (t.isNotEmpty()) {
            // 状态行按用户裁定不上屏 ⟹ 不写 visibility=VISIBLE；代价是 err/warn 提示用户看不到（已知，非遗漏）。
            statelineLead.text = if (err) "!" else "▲"   // 稿 L291 err/warn 两档
            stateline.text = t
            // 稿 L288  c = err ? ink : warn ? ac : ink3
            stateline.setTextColor(act.attrColor(if (err) "colorInk" else "colorPrimary"))
            status.visibility = View.GONE
        } else {
            stateline.visibility = View.GONE
            status.visibility = View.GONE
        }
    }

    /** @param allowSelfRefresh 缓存命中时是否后台补一次更新的日线批次；统一轮分发路径传 false（本页不许再拉）。 */
    fun mkLoad(
        forceRefresh: Boolean = false,
        allowSelfRefresh: Boolean = true,
        allowNetwork: Boolean = true,
    ) {
        hideSug()
        val su = MktData.canonicalSym(symInp.text.toString())
        if (su.isEmpty()) {
            mkStatus("先输入品种", true)
            return
        }
        // All downstream request/cache/persistence paths use this canonical UI boundary.
        val type = MktData.symType(su)
        lastType = type
        val symChanged = su != lastSym
        // 周期切换也要认出来：只判 symChanged 时切周期无动作，失败会留下整屏上一周期的数且无一字说明。
        // 判据必须在 applyWinDefaults 之前取 —— 它换品种时会把 tf 覆盖成该品种默认周期。
        val tfChanged = tf != lastTf
        // t2SrcReset 必须在这里：不清的话上一轮的留底会把这轮真取数说成「上次取到的」。
        t2SrcReset()
        lastTf = tf
        lastSym = su
        // 按品种把开关与 chart.skipFirstSup 同步到存值：首次载入/换品种/同品种刷新都要，且须在 clearForNewSymbol 与取数之前。
        syncSkipForSymbol(su)
        // 本页没有标题节点：品种标识由价格卡右上的 mkt_venue 承担，不许把品种代码写回顶栏。
        if (symChanged) applyWinDefaults()
        // 根数:空→该品种已确认默认;越界→clamp(15..100),不报错不崩(稿KMIN/KMAX)

        // 稿MK.mkt：cmdty 用中文名（有则「中文名 代码」），其余按类型前缀。
        // 取数用 fetchN（定档）、显示用 n（用户填的）：键不随 n 变 ⟹ 改根数命中同一份缓存，不重取；否则等于没分离。
        val fetchN = MktData.FETCH_N
        val mkt = when (type) {
            "cmdty" -> MktSuggest.favName(su).let { if (it.isEmpty()) su else it + " " + su }
            "crypto" -> "币 $su"
            "gold" -> "黄金 $su"
            "silver" -> "白银 $su"
            "kr" -> "韩股 $su"
            // Unsupported input formats use the central message; supported A/H codes have Tencent legs.
            "unsupported" -> MktData.unsupportedText(su)
            else -> "美股 $su"
        }


        // 换品种清空行情区（原因与范围见 [clearForNewSymbol]）；切周期则保留旧数据 + 立刻标注，不清屏不重画。
        if (symChanged) {
            clearForNewSymbol()
            // 换了品种 ⟹ 上一笔「等统一轮」作废（它等的是另一个品种）。
            unifiedWaitKey = ""
            unifiedWaitHandler.removeCallbacks(unifiedWaitRunnable)
        } else if (tfChanged) {
            // 「取数中」只在真出网时出现：打点下沉到三条加载器的出网前与 onUnifiedFetchStart，切周期本身不标。
        }

        // 步长阈值按当前品种取：只存 mkt_last_sym 那一个品种会让 autoGridN 恒 null（见 MainActivity.stepThrFor）。
        if (symChanged) act.stepThrFor(su)
        // 同一 品种+周期 此刻已在取 ⟹ 重复入口，不开第二口：判据问数据层 MktData.inFlightFor。
        // 用本页 requestInFlight 不行：它会被留底渲染的收尾复位，那一刻后台还在取。
        // 统一轮管这笔时不走这条：要 [deferToUnified] 等它，跳过就没有等待登记，落地后屏上仍空着。
        // 位置：lastSym 之后（onUnifiedDataReady 要按品种比对）、reqSeq++ 之前（动了会中止在飞那一口）。
        val stRound = unifiedStateProvider?.invoke(su, tf) ?: 0
        if (!forceRefresh && stRound == 0 && MktData.inFlightFor(su, tf)) {
            android.util.Log.i("MktFeed", "同一品种已在取，跳过重复入口: $su tf=$tf")
            return
        }
        val seq = ++reqSeq
        requestInFlight = true
        inFlightSeq = seq
        inFlightTf = tf
        inFlightN = curN()
        // 不支持的格式必须可见且与源/网络失败区分：文案直接写全屏唯一可见的 mkt_srcname，且不发请求。
        if (type == "unsupported") {
            paintUnsupported(su)
            finishLoad(seq)          // 复位 requestInFlight（seq == inFlightSeq 才生效）
            return
        }
        // 冷启动只恢复身份/窗口，不出网：目标并进 MainActivity 第一拍统一拉取，落地后 onUnifiedDataReady 按缓存重画。
        // 进页面时的补刷仍走 attach 闸（见 onViewAttachedToWindow）。
        if (!allowNetwork) {
            finishLoad(seq)
            return
        }
        // 统一轮正在拉同一 品种+周期 ⟹ 等它，不开第二口；统一轮落地后按缓存重画。
        val roundSt = if (!unifiedWaitBypass) (unifiedStateProvider?.invoke(su, tf) ?: 0) else 0
        if (roundSt > 0) {
            // 状态 1 = 这一笔已开飞（真出网），才标「取数中」；2 = 只登记未开飞，标了就是「还没拉却说在拉」。
            if (roundSt == 1) t2MarkStale()
            deferToUnified(su, tf, seq)
            return
        }
        // 绝不落入下方商品兜底（ashare 漏分支是同类事故）。
        if (type == "stock" || type == "kr" || type == "ashare" || type == "hk") {
            loadStockParallel(su, fetchN, mkt, seq, forceRefresh, allowSelfRefresh)
            return
        }
        if (type == "crypto") {
            loadCryptoParallel(su, fetchN, mkt, seq, forceRefresh)
            return
        }
        // 贵金属/商品按品种收敛（gold→GC=F、silver→SI=F、cmdty→原码*00Y）；K 线用当前控件值，不受距离窗口冻结影响。
        // 映射收敛到 MktData.fetchKeyOf：MktData.legsOf 比对腿批次品种要用同一张映射，两处各写一份迟早漂移。
        val ysym = MktData.fetchKeyOf(su)
        val loadTf = tf
        val loadSym = su
        val loadSeq = seq
        val loadKey = ysym
        // 源名从真实腿链派生（黄金/白银/大宗=东财，见 MktData.metalLegs）。
        mkStatus(MktData.legsText(loadSym), false)
        t123PaintNoData()   // t123:取数中不先打实心点
        // 贵金属补上缓存回底：按品种单源，源一限流就彻底空白，哪怕上次刚存过。
        // ① 内存缓存命中就直接画、不发请求 ② 否则读磁盘留底先画、状态行维持「拉取中」 ③ 后台照抓，抓到覆盖并 store。
        // 键用 ysym（GC=F / SI=F / 原码）不是屏上显示名：fetchMetals 与 MktSave 都用 ysym 的键。
        val ckM = MktData.MktCache.key(loadKey, loadTf, fetchN)
        if (!forceRefresh) {
            MktData.MktCache.getSnapshot(ckM)?.let { snapshot ->
                val vs = snapshot.values
                MktData.publishCachedLegs(loadKey, vs, if (snapshot.at > 0L) snapshot.at else -1L)
                renderAgg(MktData.aggregate(vs), mkt, loadSeq, loadSym, loadTf)
                return   // 普通加载命中内存缓存就复用；定时刷新会跳过此早退
            }
        }
        var hadSavedM = false
        MktData.MktSave.saved(ckM)?.let { sv ->
            hadSavedM = true
            // 标出「这批是留底」（只认同周期 ⟹ 写「上次取到的」，不是「上一周期」）。
            t2SrcSaved = true
            // 记下数据真实年龄（不是画上屏那一刻）。
            val savedAgeMs = MktData.MktSave.savedAgeMs(ckM)
            t2SrcSavedAgeMs = savedAgeMs
            // 留底已是美元价(_u=1)，不再 fxify —— 二次折算会让价格越刷越偏。
            val savedAt = if (savedAgeMs >= 0L) System.currentTimeMillis() - savedAgeMs else -1L
            MktData.publishCachedLegs(loadKey, sv, savedAt)
            renderAgg(MktData.aggregate(sv), mkt, loadSeq, loadSym, loadTf)
            mkStatus(MktData.legsText(loadSym), false)   // t6:源名从真实腿链派生（同上）
        }
        if (!hadSavedM) mkStatus(MktData.legsText(loadSym), false)
        // 走到这里说明本键缓存未命中，下面这一口是真出网（留底已在上面画完）。
        if (loadSeq == reqSeq) t2MarkStale()
        Thread {
            try {
                // 走唯一取数口（同股票路径）：取数 + 折算 + 缓存/账本都在里面。
                val vs = MktData.acquire(loadKey, loadTf, refresh = true, requestId = "metal:$loadSeq")
                if (vs.isEmpty()) throw IllegalStateException("null")
                if (loadSeq != reqSeq || lastSym != loadSym) return@Thread
                val ag = MktData.aggregate(vs)
                act.runOnUiThread {
                    if (!loadCurrent(loadSym, loadSeq)) return@runOnUiThread
                    t2SrcFresh()
                    renderAgg(ag, mkt, loadSeq, loadSym, loadTf)
                }
            } catch (e: Exception) {
                act.runOnUiThread {
                    if (!loadCurrent(loadSym, loadSeq)) return@runOnUiThread
                    // 有留底就不报错：留底顶着 + 标注，不当失败处理。
                    if (hadSavedM) {
                        val ageMs = MktData.MktSave.savedAgeMs(ckM)
                        mkStatus("各行情源均不可达 · 展示缓存数据" +
                            (if (ageMs > 0) "（" + t118Ago(System.currentTimeMillis() - ageMs) + "）" else ""),
                            true)
                        // 这里不要再调 t123PaintNoData()：它会把留底画好的图抹掉。
                        t2MarkStale(true)
                    } else {
                        // ⑩ 不再把异常整个丢掉: MktData 已经分好了 none/down, 这里翻成稿的原文
                        mkStatus(t210FailText(e.message, curSym()), true)
                        // 保留旧数据 + 标注「上一周期（X）数据 · N 分钟前」（见 [t2Stale]），不调 t123PaintNoData（它只说「未取到」）。
                        t2MarkStale(true)
                    }
                    finishLoad(loadSeq) // D4:失败也要消费标记,否则下次同品种不再回填
                }
            }
        }.start()
    }

    private fun renderAgg(
        ag: Agg,
        mkt: String,
        seq: Int,
        loadSym: String,
        loadTf: String,
        allowAuxRequests: Boolean = true,
    ) {
        // Render only the immutable loader identity that produced this aggregate.
        if (!loadCurrent(loadSym, seq) || loadTf != tf) return
        // ── 显示侧分离：只画最后 curN() 根 ──
        val show = ag.ks.takeLast(curN())
        lastKs = show
        // 完整那一批（未裁剪）+ 身份：[redrawForN] 改根数时就地重画用。
        lastAgg = ag
        lastAggMkt = mkt
        lastAggSym = loadSym
        lastAggTf = loadTf

        lastMkt = mkt
        // 一轮渲染只读一次报价快照（t2Snap）：价 / 涨跌 / 源名三处都读它，否则同屏不同源。
        val batchDaily = MktData.lastDailyOf(loadSym)
        // 覆盖期内的新快照（即便还在新鲜期内）也优先取用，否则会一直用旧值直到过期。
        t2Snap = MktData.quoteForPrice(
            MktData.quoteForDisplay(loadSym),
            MktData.batchAnchor(loadSym, show.lastOrNull()?.t ?: 0L)
        )

        // 自选复用：把刚画完的 K 线发布给 FavDist（同一批、零请求）。
        try { MktData.LastChart.put(loadSym, loadTf, show) } catch (_: Exception) {}
        // onChartReady 的契约是「新一批落地」，不是「又画一遍」：身份没变就不发，否则自选↔行情互咬成无限环。
        val batchId = "$loadSym|$loadTf"
        val batchSig = "${ag.ks.size}@${ag.ks.lastOrNull()?.t ?: 0L}"
        val isNewBatch = publishedBatches[batchId] != batchSig
        if (isNewBatch) publishedBatches[batchId] = batchSig
        // 数据落地后通知自选页（丢弃它的旧距离缓存，按这一批重算）。
        if (isNewBatch) try { onChartReady?.invoke(loadSym) } catch (_: Exception) {}
        // 屏上这批数据的批次代号唯一写者：必须在 chart.setData 之前写（onDraw→onInfo 立刻要读）。
        shownSeq = seq
        // 现价口径：盘中用盘中报价、收盘用收盘价；图内选线、卡头、自选「距支撑」必须同一个数（唯一真源 [lastCurPx]）。
        // 收盘价也走 [MktData.currentCloseOf]：当日日线收盘优先，否则本批末根收盘。
        curClose = MktData.currentCloseOf(batchDaily?.close, show.lastOrNull()?.c ?: 0.0)
        applyCurrentPrice(t2Snap, curClose)
        chart.setData(show)
        // 日期范围独占行与 srcNote 已删；来源信息由底部状态行与源状态行承载。
        // 现价取同域 /info 的当日实时价：historical 只回已完成交易日，末根永远是 T-1 收盘。
        // 拿不到实时价就照旧画 historical 末根（K 线必须出来），源名照实写「收盘价 · 源名 · 日期」。
        // 价与涨跌必须一起写、同一份快照；被拒/无报价时用 LastDaily 的 close/prevClose（不能用月线开→收，那是月涨跌）。
        val live = t2Snap?.takeIf { it.dayOk }
        // 价格文本也读 [lastCurPx]，与图内选线同一个数。
        price.text = MktData.mkFmt(if (lastCurPx > 0.0) lastCurPx else curClose)
        if (live != null) {
            chg.text = "%+.2f (%+.2f%%)".format(live.netChg, live.pct)
            chg.setTextColor(act.attrColor(if (live.netChg >= 0) "colorTeal" else "colorRed"))
        } else if (batchDaily != null && batchDaily.close > 0.0 && batchDaily.prevClose > 0.0) {
            val d = batchDaily.close - batchDaily.prevClose
            chg.text = "%+.2f (%+.2f%%)".format(d, d / batchDaily.prevClose * 100.0)
            chg.setTextColor(act.attrColor(if (d >= 0) "colorTeal" else "colorRed"))
        }
        // onInfo(爆仓价联动)已经跑完,此刻再收尾
        finishLoad(seq)
        if (allowAuxRequests) paintTgt(ag, seq)
        // 画完就撤「上一周期」标注（失败态才保留）：成功态屏上就是本周期数据，标注留着又是骗人。
        // 位置必须在 chart.setData 之后：onInfo 那次 t102PaintSourceRow 还是带标注的。
        // 这里也是「屏上数据的周期」唯一写者：只有真画上去才写，与 lastTf（请求周期）无关。
        t2ShownTf = MktData.tfName(loadTf)
        t2ShownAt = System.currentTimeMillis()
        t2ShownCount = show.size
        // 记下「这批数据哪来的」：标注靠它区分「上次取到的」与「上一周期」。
        t2ShownSaved = t2SrcSaved
        // 留底路径记下数据真实年龄（说「多久之前」用它，不用画上屏那刻）。
        t2ShownAgeMs = if (t2SrcSaved) t2SrcSavedAgeMs else 0L
        t2ClearStale()
    }

    // ④ 涨跌额独立行 + ⑥ 交易所/时点；OHLC+Vol 整行删除后本函数只管 meta。
    // info.o 仍要读（涨跌额要用），info.h/l/c/vol 已无显示用途；字段全部保留（K 线取数不经过本函数）。
    private fun refreshSupBlock() {
        val on = chart.skipFirstSup
        val show = lastShownSup
        val explained = on && lastEmptyReason != SupSkip.Empty.NONE
        supBlock.visibility = if (show.isNotEmpty() || explained) View.VISIBLE else View.GONE
        supRow1.visibility = if (show.isNotEmpty()) View.VISIBLE else View.GONE
        if (show.isNotEmpty()) {
            sup1.text = MktData.mkFmt(show[0])
            supEmpty.visibility = View.GONE
            supEmpty.text = ""
        } else {
            sup1.text = ""
            if (explained) {
                supEmpty.visibility = View.VISIBLE
                supEmpty.text = if (lastEmptyReason == SupSkip.Empty.SKIPPED) SUP_EMPTY_SKIPPED
                else SUP_EMPTY_MISS
            } else {
                supEmpty.visibility = View.GONE
                supEmpty.text = ""
            }
        }
    }

    private fun t106PaintMeta(info: MktInfo, reason: SupSkip.Empty) {
        val ink = act.attrColor("colorInk")
        // 本函数由 MktView.onDraw 的 onInfo 调用（绘制途中）⟹ 只能做文本/可见性这类轻改动，不许改视图树。
        // 卡头中段读数 = info.count = 实际画出来的根数（vp.ks.size），无数据时 0。
        paintBlkh(info.count)
        // 美股涨跌必须跟现价同一个口径：用 /info 的 netChange/percentageChange（相对上一交易日收盘，与实时同源同刻）。
        // 非实时（降级成收盘价）时不取它：那时屏上价格是 historical 末根，两者不同源，混用就是新的骗人。
        // 报价只读本轮快照（t2Snap，renderAgg 开头读一次），不另读 liveQuoteOf。
        val live = t2Snap?.takeIf { it.dayOk }
        // 被拒报价时按 LastDaily 的「最新日线 close − 前一日 close」写日涨跌。
        val daily = MktData.lastDailyOf(curSym())
        val col = when {
            live != null -> if (live.netChg >= 0) act.attrColor("colorTeal") else act.attrColor("colorRed")
            daily != null && daily.prevClose > 0.0 ->
                if (daily.close >= daily.prevClose) act.attrColor("colorTeal") else act.attrColor("colorRed")
            info.chgUp -> act.attrColor("colorTeal")
            else -> act.attrColor("colorRed")
        }
        // ④ 涨跌额:现价下独立一行
        if (live != null) {
            chg.text = "%+.2f (%+.2f%%)".format(live.netChg, live.pct)
            chg.setTextColor(col)
        } else if (daily != null && daily.close > 0.0 && daily.prevClose > 0.0) {
            val d = daily.close - daily.prevClose
            chg.text = "%+.2f (%+.2f%%)".format(d, d / daily.prevClose * 100.0)
            chg.setTextColor(col)
        } else if (info.o > 0) {
            chg.text = "%+.2f (%+.2f%%)".format(info.c - info.o, (info.c - info.o) / info.o * 100.0)
            chg.setTextColor(col)
        } else { chg.text = ""; chg.setTextColor(ink) }
        // 涨跌也来自同一份快照：这里再断言一次「屏上价格 ↔ 快照」同源（源名那条在 t102PaintSourceRow）。
        t2AssertSameSource()
        // 支撑价位块：supShow[0] = 屏上那一条支撑（从高价往低价扫），与图上画的那条线同一个数。
        // supShow 已是跳过规则作用后的屏上序列（唯所有者 SupSkip.shownPairs），这里只消费、不重算。
        // 可见性统一由 refreshSupBlock() 给（spec §4.6）：无值但有解释 → 只显示空态行；关态无支撑 → 整块 GONE。
        lastShownSup = info.supShow
        lastEmptyReason = reason
        refreshSupBlock()
        // ⑤ Vol 已随整行删除（见 page_mkt.xml），字段仍在 MktInfo 里。
        val sym = lastSym
        val crypto = sym.isNotEmpty() && MktData.symType(sym) == "crypto"
        // t122：交易所名由品种所属市场推导，不再硬编码 NASDAQ。
        val ty = if (sym.isEmpty()) "" else MktData.symType(sym)
        // 相位一律按本地时钟推（美股 GMT-4 / 韩股 GMT+9 / A·H GMT+8），都不认节假日日历。
        val phase = when (ty) {
            "stock" -> when (MktData.marketPhase()) {
                "open" -> "开盘"; "pre" -> "盘前"; "post" -> "盘后"; else -> "收盘"
            }
            "kr" -> t122Phase()
            "ashare", "hk" -> cnPhase(ty)
            else -> "收盘"
        }
        // 顶部品种搜索框已删：品种代码由价格卡右上的 mkt_venue 承担，不许再塞回顶栏。
        val showSym = if (sym.endsWith("USDT")) sym.dropLast(4) else sym
        // 品种中文名异步回填：回来后必须再判品种没变，否则会把上一个品种的名字写上去。
        val paintVenue = {
            val nameZh = if (sym.isEmpty()) "" else MktSuggest.favName(sym)
            val head = if (nameZh.isEmpty()) showSym else nameZh + " " + showSym
            venueT.text = when {
                sym.isEmpty() -> ""
                crypto -> head + " · 实时"
                else -> head + " · " + phase
            }
        }
        paintVenue()
        MktSuggest.lookupNameAsync(sym) {
            if (sym == curSym()) paintVenue()
        }
        // 稿 L566 的 GMT-4 只是美股那个例子，稿没规定其他市场的时区；crypto/gold/silver/cmdty 编不出来就不写时区。
        // 页面大标题仍是「行情」（稿定）：这里只动这一行文本，不新增节点、不改字号/布局。
        // 「收盘时点」那行不再上屏（黄金/商品恒 00:00:00，美股与「{代码} · 收盘」重复）。
        // 节点与绑定保留（XML 里 gone）：删节点会让 findViewById(mkt_time) 拿到 null 并 NPE —— 本仓既有教训。
    }

    /** 港股/A 股相位：主板时段 + 午休，与韩股同口径（只看本地时钟，不含节假日/半日市）。 */
    private fun cnPhase(ty: String): String {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("GMT+8"))
        val dow = cal.get(java.util.Calendar.DAY_OF_WEEK)
        if (dow == java.util.Calendar.SATURDAY || dow == java.util.Calendar.SUNDAY) return "休市"
        val m = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        // 港股 09:30-12:00 / 13:00-16:00；A 股 09:30-11:30 / 13:00-15:00。
        val (pre, close1, open1, close2) = if (ty == "hk")
            listOf(9 * 60 + 30, 12 * 60, 13 * 60, 16 * 60)
        else
            listOf(9 * 60 + 30, 11 * 60 + 30, 13 * 60, 15 * 60)
        return when {
            m < pre -> "盘前"
            m < close1 -> "开盘"
            m < open1 -> "午休"
            m < close2 -> "开盘"
            else -> "收盘"
        }
    }

    /** 韩股相位：KRX 09:00-15:30（GMT+9）。 */
    private fun t122Phase(): String {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("GMT+9"))
        val dow = cal.get(java.util.Calendar.DAY_OF_WEEK)
        val min = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        val weekend = dow == java.util.Calendar.SATURDAY || dow == java.util.Calendar.SUNDAY
        val lo = 9 * 60          // KRX 09:00 开盘
        val hi = 15 * 60 + 30    // KRX 15:30 收盘
        return when {
            weekend -> "休市"
            min in lo until hi -> "开盘"
            min < lo -> "盘前"
            else -> "收盘"
        }
    }

    // 原名 t106SyncKBar：随滑杆删除摘掉了「滑杆进度回填」，只留「raw < KMIN 上红」。
    // 不能整个删：那是 `few` 的上红显示（稿 L548 few?d−:ink），与「拒绝计算支撑」同一条行为；输入框是唯一入口，本函数是唯一上红通路。
    private fun t106SyncKCount() {
        // 稿 L548：few = bars<15，跌色 colorRed（涨绿跌红不许翻转）；判据读输入框原始值 rawN。
        // kVal 已被 setKVal clamp 到 KMIN..KMAX ⟹ 现状恒「不是不足」；这条上红留给将来放开键盘直入。
        val raw = rawN()
        kValT.setTextColor(act.attrColor(if (raw != null && raw < KMIN) "colorRed" else "colorInk"))
    }


    // 汇率异步到达：说明行重画；当前品种按新缓存键重载（同汇率→缓存命中只重画，汇率变了→键变→重抓并按新汇率折算）。
    fun fxArrived() {
        if (lastSym.isEmpty()) return
        if (MktData.canonicalSym(symInp.text.toString()) == lastSym) mkLoad()
    }

    // 预测价三条来源：美股 Nasdaq 机构目标均价；韩股 Naver consensusInfo；大宗/金银 历史最高×1.10、币 ×1.20。
    // 取不到时整行 GONE，不许编造值。
    private fun paintTgt(ag: Agg, seq: Int) {
        if (seq != reqSeq) { tgt.visibility = View.GONE; return }
        val cur = if (lastCurPx > 0.0) lastCurPx else (ag.ks.lastOrNull()?.c ?: 0.0)
        val sym = lastSym
        val isStock = lastType == "stock"
        // 现在只有美股走 [MktData.fetchTgt]（Nasdaq 官方 analyst/targetprice，NYSE 票同样有）。
        val kind = MktData.symType(sym)   // crypto / cmdty / gold / silver / ...
        /** 品种是否还是当前显示的那个。两道守卫缺一不可：seq == reqSeq 且 canonicalSym(输入框) == sym。 */
        fun stillSame(): Boolean =
            seq == reqSeq && MktData.canonicalSym(symInp.text.toString()) == sym
        // 步长阈值那条腿可能还没跑完，先等它把日线缓存写进来再算预测价。
        val run = { ->
            Thread {
                // 股票腿的目标价也要按天缓存（MktSave.predSave，日界取同一天）：否则每次进行情页都重打一次请求。
                // 币/商品的 predTarget 自带按天缓存；不把它再包一层，再包等于重复查询。
                val ck = MktData.canonicalSym(sym)
                val day = java.time.LocalDate.now().toString()
                val prevDay = java.time.LocalDate.now().minusDays(1).toString()
                // 股票腿补「查前一天」兜底：当天缓存 miss 就整行消失，用户看不到任何价；查顺序 day → network → prevDay。
                val v: Double? = if (isStock) {
                    MktData.MktSave.predLoad(ck, day)
                        ?: run {
                            val t = MktData.fetchTgt(sym)?.avg
                            if (t != null && t > 0) {
                                MktData.MktSave.predSave(ck, day, t)
                                t
                            } else {
                                MktData.MktSave.predLoad(ck, prevDay)
                            }
                        }
                } else if (lastType == "kr") {
                    // 用户裁定：韩股目标价改真取数（Naver consensusInfo），取不到就整行 GONE。
                    MktData.MktSave.predLoad(ck, day)
                        ?: run {
                            val tv = MktData.fetchTgtKr(ck)?.avg
                            if (tv != null && tv > 0) MktData.MktSave.predSave(ck, day, tv)
                            tv ?: MktData.MktSave.predLoad(ck, prevDay)
                        }
                } else MktData.predTarget(sym)
                act.runOnUiThread {
                    // 预测价不许混进策略口径：按品种类型各自取真源；类型判不出来就整行 GONE，不猜。
                    if (!stillSame()) return@runOnUiThread
                    if (v == null || cur <= 0) {
                        tgt.visibility = View.GONE
                        return@runOnUiThread
                    }
                    // 只留值，不留解释性文字。
                    val staleNote = if (lastType == "kr") MktData.FX.staleNote("KRW") else ""
                    // label 左 / value 右（稿 .mk-metric）；旧汇率尾注跟着数值走（「（前一日）」尾注已移除）。
                    tgtL.text = tgtLabel(kind)
                    tgtV.text = MktData.mkFmt(v) + staleNote
                    tgt.visibility = View.VISIBLE

                }
            }.start()
        }
        // 判据不得在 UI 线程同步调 predTarget：内含网络请求，主线程必抛 NetworkOnMainThread ⟹ 恒 null ⟹ 恒延迟 ⟹ 旧串台复活。
        run()
        act.runOnUiThread {
            act.getWindow().getDecorView().postDelayed({
                if (tgt.visibility != View.VISIBLE && stillSame()) run()
            }, 2500)
        }
    }

    /** 行首标签按品种类型走，避免把「历史最高×1.1」也叫成「机构目标均价」。 */
    private fun tgtLabel(kind: String): String = when (kind) {
        "crypto" -> "预测价(最高×1.2)"
        "cmdty", "gold", "silver" -> "预测价(最高×1.1)"
        else -> "机构目标均价"
    }

    // ---------- 股票单腿渲染（Nasdaq；韩股 Naver 同走本函数） ----------
    private fun renderStock(
        v: VendorKs,
        mkt: String,
        seq: Int,
        loadSym: String,
        loadTf: String,
    ) {
        if (!loadCurrent(loadSym, seq) || loadTf != tf) return
        renderAgg(MktData.aggregate(listOf(v)), mkt, seq, loadSym, loadTf)
    }

    /**
     * 只刷实时价那两行（缓存命中路径用，见 `loadStockParallel`）。
     *
     * 本函数不再自己发 /info：报价只有统一拉取那一轮一个来源，两处都写进同一份缓存。
     * 因此是纯读：不发请求、不动缓存、不换源，只把现价/涨跌/源名刷成同一份快照。
     */
    private fun t2RefreshLive(
        s: String,
        seq: Int,
        cnt: Int,
        loadSym: String,
        anchorT: Long,
    ) {
        // 闸只有一份实现（[MktData.inFlightFor]）：两处各写一份迟早漂移。
        val q = MktData.quoteForPrice(MktData.quoteForDisplay(s), anchorT) ?: return
        if (!loadCurrent(loadSym, seq)) return
        // 这一轮渲染的报价快照也一起更新：现价/涨跌/源名三处必须仍是同一份。
        t2Snap = q
        // 现价走唯一口径（与 renderAgg 同一条公式）⟹ 脏价/无穷值不上屏。
        val close = MktData.currentCloseOf(
            MktData.lastDailyOf(loadSym)?.close, lastKs.lastOrNull()?.c ?: 0.0
        )
        applyCurrentPrice(q, close)
        price.text = MktData.mkFmt(lastCurPx)
        chg.text = "%+.2f (%+.2f%%)".format(q.netChg, q.pct)
        chg.setTextColor(act.attrColor(if (q.netChg >= 0) "colorTeal" else "colorRed"))
        t102PaintSourceRow(cnt)
    }

    // 形参由 `n` 改名 `fetchN`：它收到的是 [mkLoad] 定档后的取数根数，不是用户填的值。
    private fun loadStockParallel(
        s: String, fetchN: Int, mkt: String, seq: Int, forceRefresh: Boolean = false,
        allowSelfRefresh: Boolean = true
    ) {
        val loadTf = tf
        val loadSym = MktData.canonicalSym(s)
        val loadSeq = seq
        val loadKey = loadSym
        val ck = MktData.MktCache.key(loadKey, loadTf, fetchN)
        if (!forceRefresh) MktData.MktCache.getSnapshot(ck)?.let { snapshot ->
            val vs = snapshot.values
            val cacheAt = snapshot.at
            val win = MktData.pickStockWinner(vs)
            // 缓存命中也要把「这批数据来自哪个源」记进账本，否则源名行只能显示「未取到」。
            MktData.publishCachedLegs(loadKey, vs, if (cacheAt > 0L) cacheAt else -1L)
            renderStock(win, mkt, loadSeq, loadSym, loadTf)
            // 缓存命中不发取数请求，但屏上那两行实时价要按同一份快照刷新（见 [t2RefreshLive]）。
            // 闸只有一份实现（[MktData.inFlightFor]）：两处各写一份迟早漂移。
            val aggLive = MktData.aggregate(listOf(win))
            t2RefreshLive(loadKey, loadSeq, aggLive.ks.size, loadSym,
                MktData.batchAnchor(loadSym, aggLive.ks.lastOrNull()?.t ?: 0L))
            // 不靠绕过 5 分钟缓存让 K 线变新：那等于「每次都出网」；要更新走统一轮（wantLive=true）。
            val dailyAt = MktData.lastDailyOf(loadKey)?.at ?: 0L
            // 统一轮分发路径 allowSelfRefresh=false：本页不许再补一次日线（那会是第二个取数口）。
            if (allowSelfRefresh && MktData.cacheOlderThanDaily(dailyAt, cacheAt)) {
                android.util.Log.i("MktFeed",
                    "缓存落后于日线批次，后台刷新一次: $loadKey tf=$loadTf cacheAt=$cacheAt dailyAt=$dailyAt")
                loadStockParallel(s, fetchN, mkt, seq, forceRefresh = true)
            }
            return
        }
        // 有留底先把上次的画出来顶着（状态行写源链名），不闪空/不闪无源；后台照抓，抓到覆盖。
        var hadSaved = false
        // 源名从真实腿链派生（MktData.legNames），不写死：换源/加减腿不用回来改文案。
        val legsTxt = MktData.legsText(s)
        MktData.MktSave.saved(ck)?.let { sv ->
            hadSaved = true
            // 标出「这批是留底」（只认同周期 ⟹ 写「上次取到的」，不是「上一周期」）。
            t2SrcSaved = true
            // 记下数据真实年龄（不是画上屏那一刻）。
            val savedAgeMs = MktData.MktSave.savedAgeMs(ck)
            t2SrcSavedAgeMs = savedAgeMs
            // 留底同样要有账可查；缺少旧时间戳时传未知值，不能用 now-(-1) 伪造新鲜度。
            val savedAt = if (savedAgeMs >= 0L) System.currentTimeMillis() - savedAgeMs else -1L
            MktData.publishCachedLegs(loadKey, sv, savedAt)
            renderStock(MktData.pickStockWinner(sv), mkt, loadSeq, loadSym, loadTf)
            mkStatus(legsTxt, false)
        }
        if (!hadSaved) mkStatus(legsTxt, false)
        // 缓存命中在上面已 return，走到这里必然出网，此刻才标「取数中」。
        if (loadSeq == reqSeq) t2MarkStale()
        // 失败文案由 fetchStocks 分类给出（抛异常 = 东财不可达 / 返回空 = 没这个代码），这里只做翻译。
        Thread {
            var res: List<VendorKs>? = null
            var why: String? = null
            var fxBad = false
            try {
                // 改走唯一取数口 [MktData.acquire]（取数 + 折算 + 缓存/账本都在里面），本页不再自己拼腿。
                res = MktData.acquire(
                    loadKey, loadTf, refresh = true,
                    wantLive = true, stillCurrent = { loadSeq == reqSeq },
                    requestId = "stock:$loadSeq")
            } catch (_: MktData.FxMissing) {
                fxBad = true
            } catch (e: Exception) {
                why = e.message
            }
            val out = res
            val err = why
            act.runOnUiThread {
                if (!loadCurrent(loadSym, loadSeq)) return@runOnUiThread
                if (fxBad) {
                    // 折算失败 ⟹ 不给 K 线，走既有「无源」态（未折算的值绝不能上屏/入缓存）。
                    mkStatus("汇率未取到 · " + curSym() + " 不出 K 线（避免用原币当美元）", true)
                    t2MarkStale(true)
                    finishLoad(loadSeq)
                    return@runOnUiThread
                }
                if (out == null || out.isEmpty()) {
                    // 有留底就不报错：留底顶着，状态行维持「拉取中 · 同一源不重试」；报错只在「既没新数据、又从没抓过」时。
                    // 稿 L516 down：各行情源均不可达 · 展示 HH:MM 缓存数据（N 小时前）—— 时刻是 MktSave 存的，不是编的。
                    if (hadSaved) {
                        val ageMs = MktData.MktSave.savedAgeMs(ck)
                        mkStatus("各行情源均不可达 · 展示缓存数据" +
                            (if (ageMs > 0) "（" + t118Ago(System.currentTimeMillis() - ageMs) + "）" else ""),
                            true)
                    }
                    else mkStatus(err ?: "行情拉取失败(网络或品种名不对)", true)
        // 失败必须可见，且不许把上一周期的数当本周期：全屏唯一恒可见的 mkt_* 文本位就是 mkt_srcname。
        // 所以失败原因写在那里，不动布局、不点亮任何被裁定隐藏的行；保留旧数据但整块标注（见 [t2Stale]）。
        // K 线没拿到 ≠ 实时价没拿到：有新鲜报价就照实重画，只有报价也不新鲜时才撤实时标记。
        val live = MktData.liveQuoteOf(loadSym)
        if (live == null || !live.fresh()) MktData.clearLiveQuote(loadSym)
        t2MarkStale(true)
        if (live != null && live.fresh()) {
            t2SrcFresh()
            t2RefreshLive(loadSym, loadSeq, lastKs.size, loadSym,
                MktData.batchAnchor(loadSym, lastKs.lastOrNull()?.t ?: 0L))
        }
                    finishLoad(loadSeq) // D4
                    return@runOnUiThread
                }
                // 折算失败已被 acquire 以 FxMissing 报上来（见上面的 fxBad 分支）；走到这里说明已折算且已入缓存 ⟹ 直接画。
                if (!loadCurrent(loadSym, loadSeq)) return@runOnUiThread
                t2SrcFresh()
                renderStock(MktData.pickStockWinner(out), mkt, loadSeq, loadSym, loadTf)
            }
        }.start()
    }

    // ---------- 币多腿：按 cryptoLegs() 顺序串行试，命中即停 ----------
    private fun renderCrypto(
        vs: List<VendorKs>,
        mkt: String,
        seq: Int,
        loadSym: String,
        loadTf: String,
    ) {
        if (!loadCurrent(loadSym, seq) || loadTf != tf) return
        renderAgg(MktData.aggregate(vs), mkt, seq, loadSym, loadTf)
    }

    // 同上:形参是**取数档位**,不是用户填的根数。
    private fun loadCryptoParallel(
        s: String, fetchN: Int, mkt: String, seq: Int, forceRefresh: Boolean = false
    ) {
        val loadTf = tf
        val loadSym = MktData.canonicalSym(s)
        val loadSeq = seq
        val loadKey = loadSym
        val ck = MktData.MktCache.key(loadKey, loadTf, fetchN)
        if (!forceRefresh) MktData.MktCache.getSnapshot(ck)?.let { snapshot ->
            val vs = snapshot.values
            // 缓存命中也要把来源记进账本，否则源名行显示「未取到」（用户实报 BTC）。
            MktData.publishCachedLegs(loadKey, vs, if (snapshot.at > 0L) snapshot.at else -1L)
            renderCrypto(vs, mkt, loadSeq, loadSym, loadTf)
            return
        }
        // 有留底时同股票路径：先画留底顶着 +「拉取中 · 同一源不重试」。
        var hadSaved = false
        // 币腿的源名从真实腿链派生（MktData.cryptoLegs）；cryptoLegs 现为币安单源（用户裁定「行情数据源改为一家」）。
        val legsTxtC = MktData.legsText(s)
        MktData.MktSave.saved(ck)?.let { sv ->
            hadSaved = true
            // 标出「这批是留底」（只认同周期 ⟹ 写「上次取到的」，不是「上一周期」）。
            t2SrcSaved = true
            // 记下数据真实年龄（不是画上屏那一刻）。
            val savedAgeMs = MktData.MktSave.savedAgeMs(ck)
            t2SrcSavedAgeMs = savedAgeMs
            // 留底也要有账可查；缺少旧时间戳时传未知值，不能用 now-(-1) 伪造新鲜度。
            val savedAt = if (savedAgeMs >= 0L) System.currentTimeMillis() - savedAgeMs else -1L
            MktData.publishCachedLegs(loadKey, sv, savedAt)
            renderCrypto(sv, mkt, loadSeq, loadSym, loadTf)
            mkStatus(legsTxtC, false)
        }
        if (!hadSaved) mkStatus(legsTxtC, false)
        // 缓存命中已 return，下面 fetchCryptoLeg 是真出网，此刻才标「取数中」。
        if (loadSeq == reqSeq) t2MarkStale()
        val legs = MktData.cryptoLegs(loadKey)
        // 按 cryptoLegs 顺序依次试，第一条成功即胜出，后面的腿不发请求 ⟹ 结果确定、不受网络快慢影响。
        // 顺序即优先级：cryptoLegs 的排列决定谁优先，不是「谁快用谁」。
        Thread {
            var hit: VendorKs? = null
            var hitLeg = ""
            for (leg in legs) {
                if (loadSeq != reqSeq) return@Thread
                var v: VendorKs? = null
                try {
                    v = MktData.fetchCryptoLeg(leg, loadKey, loadTf, fetchN)
                } catch (_: Exception) {
                }
                val gotLeg = v
                if (gotLeg != null) {
                    hit = gotLeg; hitLeg = leg
                    break   // ← 替补模式：赢面即止
                }
            }
            val v = hit
            val legName = hitLeg
            act.runOnUiThread {
                if (!loadCurrent(loadSym, loadSeq)) return@runOnUiThread
                if (v != null) {
                    // 折算失败就不出 K 线：加密腿今天是 USD，但规则不能靠「今天是美元」兜底 —— 三条消费点一律按返回值把关。
                    if (!MktData.FX.fxify(listOf(v), loadKey)) {
                        mkStatus("汇率未取到 · " + curSym() + " 不出 K 线（避免用原币当美元）", true)
                        // 保留屏上可见的那批，但把它的周期/缓存来源说清楚。
                        t2MarkStale(true)
                        finishLoad(loadSeq)
                        return@runOnUiThread
                    }
                    if (!loadCurrent(loadSym, loadSeq)) return@runOnUiThread
                    MktData.MktCache.put(ck, listOf(v))
                    MktData.MktSave.store(ck, listOf(v))
                    MktData.publishFavLegs(
                        loadKey,
                        listOf(MktData.LegInfo(legName, hit = true, failed = false, skipped = false)))
                    // 需要根数时的正确来源是 legsOf 那批的 info.count。
                    t2SrcFresh()
                    renderCrypto(listOf(v), mkt, loadSeq, loadSym, loadTf) // 命中即停
                } else {
                    // 全灭：留底顶着 + 泛化失败文案（与股票路径同款收尾）；稿 L516 down 那句带缓存时刻与「N 小时前」。
                    if (hadSaved) {
                        val ageMs = MktData.MktSave.savedAgeMs(ck)
                        mkStatus("各行情源均不可达 · 展示缓存数据" +
                            (if (ageMs > 0) "（" + t118Ago(System.currentTimeMillis() - ageMs) + "）" else ""),
                            true)
                    }
                    // 这里的泛化文案不能照稿细分：逐腿试时各腿的失败原因在循环内就被吃掉了，走到这里只知「没有腿命中」。
                    // 绝不能硬套一个稿文案，否则会把「源正常但没这个代码」也说成「连不上」。
                    else mkStatus("行情拉取失败(网络或品种名不对)", true)
                    // 与 loadStockParallel 的失败分支同一句话同一判据：保留旧数据 + 标注（见 [t2Stale]）。
                    MktData.clearLiveQuote(loadKey)
                    t2MarkStale(true)
                }
                finishLoad(loadSeq)
            }
        }.start()
    }
}
