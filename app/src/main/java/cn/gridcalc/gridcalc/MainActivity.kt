package cn.gridcalc.gridcalc

import cn.gridcalc.gridcalc.R
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.pow





// 维持率表只有一份（Mmr.kt，分段吸筹也要算爆仓价）：否则同一杠杆在两个页面会算出两个爆仓价。


class MainActivity : Activity() {

    private lateinit var body: FrameLayout
    private var sbTop = 0 // 状态栏 inset：真融合后垫在各页根 ScrollView 上（静止位），换页即补

    // 计算 Tab 只有一个页面：根页就是分段吸筹页。
    private lateinit var segPage: View
    /**
     * 分段吸筹页「退出即存」钩子：视图常驻、切 Tab 不掉，会丢的只有杀进程/重启 ⟹ 落 prefs 而非 Bundle。
     * 键按品种 seg_<格>_<品种> / seg_mode_<品种>（[SegStore] 唯一所有者）；写者只有生成与 onPause。
     */
    private var saveSegOnPause: (() -> Unit)? = null
    /** 品种一变就换一份数据：[showTab] 进分段页、行情页「确认」联动都走它。 */
    private var segRebind: (() -> Unit)? = null
    private lateinit var settingsPage: View
    private lateinit var mktPage: View
    private lateinit var mktPanel: MktPanel
    private lateinit var favPage: View
    private lateinit var favPanel: FavPanel
    // tab 容器在 XML 里是 FrameLayout（要叠顶条），此处按 View 持有
    private lateinit var tabFav: View
    private lateinit var tabMkt: View   // 第 4 个 tab：行情
    private lateinit var tabCalc: View
    private lateinit var tabSetup: View
    private lateinit var tabCalcLabel: TextView
    private lateinit var tabSetupLabel: TextView
    private lateinit var tabFavLabel: TextView
    private lateinit var tabMktLabel: TextView
    private lateinit var tabFavBar: View
    private lateinit var tabMktBar: View
    private lateinit var tabCalcBar: View
    private lateinit var tabSetupBar: View



    // 轨道颜色过渡按 View 记账：0 = 还没播过动画，起点用另一端终色（行情页 mkt_sup_skip 复用同一实现）。
    private data class SwitchTrackState(
        var anim: android.animation.ValueAnimator? = null,
        var bg: Int = 0,
        var stroke: Int = 0,
        /** false = 首屏初始化阶段，此期间的状态回填不播颜色过渡。 */
        var ready: Boolean = false
    )
    private val switchTrackStates =
        java.util.WeakHashMap<android.widget.Switch, SwitchTrackState>()












    private lateinit var themeFollow: View
    private lateinit var themeLight: View
    private lateinit var themeDark: View



    private var tab = "fav"
    private var mode = "follow"


    // 存的是**算出来的爆仓价位**（不是支撑线本身），供计算页主数字与记录表共用。
    // 勿改回取「第二支撑」：该口径是全 App 唯一定义（见 [liqLineFromSupport]）。
    private var currentLiqLine: Double? = null // 爆仓价 = 支撑价 × (1 − 步长阈值 × 3)：全 App 唯一定义（行情页那条线也是它）



























    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())

    // ---------- 前台定时拉取 ----------
    // 只挂生命周期：onResume → onPause 之间活着，进后台立刻停表并摘掉排队的 tick ⟹「没有存活就不拉取」结构上成立
    // （没有 WorkManager / AlarmManager / 前台服务，不注册任何后台唤醒）。
    // 周期本体在 `MktData.PULL_CYCLE_MS`（数据侧唯一所有者）；数据侧缓存有效期同口径，勿单改回 5 分钟：
    // 否则第 5~10 分钟会出现「刷新还没到点、屏上数据已被算成过期」的空窗。
    private val AUTOPULL_MS = MktData.PULL_CYCLE_MS
    /** 上次周期拉取（或前台首次进入）的时刻；跨前后台保留，用来判断回来要不要立刻补一次。 */
    private var lastAutoPullAt = 0L
    /** 前台闸：false 时 tick 被误触发也什么都不做，且不再续链。 */
    private var autoPullOn = false
    /** 冷启动首拍要额外带的行情页目标（只消费一次）；见 [onCreate] 的恢复段。 */
    private var coldStartMktTarget: MktTarget? = null
    private val autoPullTick = object : Runnable {
        override fun run() {
            if (!autoPullOn) return
            autoPull()
            uiHandler.postDelayed(this, AUTOPULL_MS)
        }
    }

    /**
     * 前台每 [AUTOPULL_MS] 真实刷新：全 app 唯一的一轮出网（目标 = 自选表每行 ∪ 行情页当前品种）。
     * 逐目标 MktData.acquire(refresh=true) 写统一缓存，再按缓存分发重画（行情页零网络）。
     * 勿改回「谁用谁拉」：否则同一品种一轮要打两三次（含缓存命中时单独再发 /info）。
     */
    private fun autoPull() {
        lastAutoPullAt = System.currentTimeMillis()
        try {
            // 刷新由唯一数据引擎负责，不由当前页决定：行情页只读统一缓存，不再绕过缓存自拉。
            // 取数失败保留旧批次与旧时间，不重算后冒充新鲜。
            val extra = ArrayList<MktTarget>()
            if (tab == "mkt" && ::mktPanel.isInitialized) {
                mktPanel.unifiedTarget()?.let { extra.add(it) }
            }
            if (::favPanel.isInitialized) {
                // 冷启动：行情页品种并进这一拍（不在自选表里也拉），消费一次即清 ⟹ 冷启动只有一轮出网。
                coldStartMktTarget?.let { t ->
                    if (extra.none { it.sym == t.sym && it.tf == t.tf }) extra.add(t)
                    coldStartMktTarget = null
                }
                android.util.Log.i("AutoPull", "tick unified: watchlist + " + extra.size + " mkt target(s)")
                favPanel.refreshFavDist(net = true, extraTargets = extra)
            }
            // 分发：自选行在 refreshFavDist 内重算重画；行情页由 MktPanel.onUnifiedDataReady() 按缓存重画。
        } catch (e: Throwable) {
            android.util.Log.w("AutoPull", "foreground refresh failed", e)
        }
    }








    companion object {
        const val ANIM_TAB = 0
        const val ANIM_FROM_R = 1
        const val ANIM_FROM_L = 2

    }

    private val pgBezier by lazy {
        android.view.animation.AnimationUtils.loadInterpolator(
            this, R.interpolator.pg_bezier)
    }
    private val pgEaseOut by lazy {
        android.view.animation.AnimationUtils.loadInterpolator(
            this, R.interpolator.pg_ease_out)
    }

    // ---------- 主题 ----------

    private fun prefs() = getSharedPreferences("gridcalc", Context.MODE_PRIVATE)

    // 主题读写全程 try/catch：失败降级为默认主题，不崩
    private fun loadMode(): String {
        val m = try {
            prefs().getString("theme", "follow")
        } catch (_: Exception) {
            null
        } ?: "follow"
        return if (m in setOf("follow", "light", "dark")) m else "follow"
    }

    private fun systemDark(): Boolean {
        return (resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
    }

    private fun resolve(mode: String): String = when (mode) {
        "dark" -> "dark"
        "light" -> "light"
        else -> if (systemDark()) "dark" else "light"
    }

    fun attrColor(name: String): Int {
        val id = resources.getIdentifier(name, "attr", packageName)
        val tv = TypedValue()
        theme.resolveAttribute(id, tv, true)
        return tv.data
    }




    /** 该品种的**日线**步长阈值（固定日线，不跟行情屏的周/月/季走）；取不到为 null。 */
    private var stepThr: Double? = null
    // 异步请求序号：只允许最新一轮（且仍是同品种）的回调写回。
    private var stepThrSeq: Long = 0L


    // hi 可空：区间上限手动填写 ⟹ 联动不写上限（null = 别碰）。
    private var segApplyLink: ((String?, String, Int?) -> Unit)? = null


    // 只存区间下限（那条支撑线）；上限手填 ⟹ 不存，现读现算。
    private var segLinkPending: Double? = null

    /**
     * 自动笔数：等比下探，格距 = 该品种日线步长阈值 s ⟹ 第 k 格 = 上限 × (1−s)^k，
     * n = ceil(ln(上限/下限) ÷ −ln(1−s))，取满足 上限×(1−s)^n ≤ 下限 的最小 n（末格不高于下限）。
     * @return 取不到步长阈值或参数不合法 ⟹ null（调用方保留用户敲的值，不硬算）
     */

private fun autoGridN(pl: Double, ph: Double): Int? {
        val s = stepThr ?: return null
        if (s <= 0.0 || s >= 1.0) return null
        if (pl <= 0.0 || ph <= pl) return null
        val denom = -Math.log1p(-s)
        if (denom <= 0.0) return null
        val raw = Math.log(ph / pl) / denom
        // 最小 n 需满足 ph*(1-s)^n <= pl；理论整数值留浮点误差容忍。
        val nearest = Math.rint(raw)
        val n = if (Math.abs(raw - nearest) <= 1e-10) nearest.toInt()
                else Math.ceil(raw).toInt()
        // 笔数下限 2（一笔不成区间）
        return if (n >= 2) n else null
    }

    /** 取该品种的日线步长阈值写进 [stepThr]：固定日线阈值，品种取行情屏最后看过的那个。
     *  拿不到 / 币种无源 ⟹ 保持 null，不硬算。
     */
    private fun loadStepThr() {
         val requestId = ++stepThrSeq
        val sym = try {
            getSharedPreferences("gridcalc", MODE_PRIVATE).getString("mkt_last_sym", "") ?: ""
        } catch (_: Exception) { "" }
        if (sym.isBlank()) { stepThr = null; return }
        val key = normSym(sym)
        MktData.stepThresholdAsync(sym) { r ->
            runOnUiThread {
                if (requestId != stepThrSeq || normSym(curCalcSym()) != key) return@runOnUiThread
                stepThr = r.v?.takeIf { it > 0 && it < 1.0 }

            }
        }
    }

    /** 进入某个品种时按**它自己**取阈值（复用行情屏/自选屏已抓的数据，不额外打网络请求）；取不到保持 null，不猜。
     *  @param sym 目标品种；与当前品种一致时才写 [stepThr]，避免异步回调串台。
     */
    internal fun stepThrFor(sym: String) {
         val requestId = ++stepThrSeq
        if (sym.isBlank()) return
        val key = normSym(sym)

        if (stepThrSym == key && stepThr != null) { return }
        MktData.stepThresholdAsync(sym) { r ->
            runOnUiThread {
                // 异步回来时可能已切到别的品种 ⟹ 只在仍是同品种时写
                if (requestId != stepThrSeq || normSym(curCalcSym()) != key) return@runOnUiThread
                stepThr = r.v?.takeIf { it > 0 && it < 1.0 }
                // 只有真的拿到数才记 stepThrSym：勿改回无条件写 —— 一次失败就把该品种永久挡住，之后不再试；
                // 取数侧对失败有 30 秒冷却（MktData.stepCompute），「再试」不等于连打接口。
            if (stepThr != null) {
                    // 阈值晚到 ⟹ 补写一次笔数（pending 只存下限，上限手填 ⟹ 现读现算）。
                    segLinkPending?.let { loN ->
                        segLinkPending = null
                        val hiN = segHiValue()
                        val n = if (hiN != null && hiN > loN) autoGridN(loN, hiN) else null
                        applySegLink(null, MktData.quantPx(loN), n)
                    }
                    stepThrSym = key
                    // 阈值晚到 ⟹ 分段页空着的笔数也补一次。
                    segAutoNFill?.invoke()

                }

            }
        }
    }

    /** 当前计算页对应的品种；异步回调判定串台用。 */
    internal fun curCalcSym(): String =
        if (::mktPanel.isInitialized) mktPanel.curSym() else ""

    private var stepThrSym: String = ""










































    /** 行情页 → 分段吸筹的爆仓价联动：爆仓价 = 支撑价 × (1 − 步长阈值 × 3)（口径见 [liqLineFromSupport]）。
     *  分段吸筹页读 [currentLiqLine] 画那条判红线。
     */
    fun linkLiqLine(sup: List<Double>, stepThr: Double) {
        val liqLine = liqLineFromSupport(sup.firstOrNull(), stepThr)
        if (currentLiqLine != liqLine) currentLiqLine = liqLine
    }
    /** 行情页「确认」→ 分段吸筹联动：下限 = 屏上那条支撑线，上限由用户手填（没有第二条支撑可当上限），
     *  笔数复用 [autoGridN] 的同一判据。
     *  ⚠ 阈值未到 / 上限没填 ⟹ 只写下限、笔数留给回调补（[segLinkPending]），不拿现价凑数；
     *  ⚠ 只在「确认后那一批」画上屏时调用，不是每次 onInfo —— 否则实时刷新会覆盖用户手改的参数。
     */
    fun linkSegFromMarket(sup: List<Double>) {
        val loN = sup.firstOrNull() ?: return
        if (loN <= 0.0) return
        // 上限是用户手填的那一格 ⟹ 联动只读它算笔数，不写。
        val hiN = segHiValue()
        val n = if (hiN != null && hiN > loN) autoGridN(loN, hiN) else null
        segLinkPending = if (n == null) loN else null
        applySegLink(null, MktData.quantPx(loN), n)
        if (n == null) stepThrFor(curCalcSym())
    }

    /** 分段页「区间上限」（用户手填那格）的读出口；钩子由 [bindSegRush] 装上（页没建好 ⟹ null ⟹ 联动只算不写）。 */
    private var segHiReader: (() -> Double?)? = null

    private fun segHiValue(): Double? = segHiReader?.invoke()

    /** 分段页「上限手填 ⟹ 补算笔数」的钩子：阈值异步晚到，上限先填好时那格笔数也要补。 */
    private var segAutoNFill: (() -> Unit)? = null

    /** 把下限/笔数写进分段吸筹并重算（页没建好则忽略）；`hiTxt` 为 null = 别碰用户手填的上限。 */
    private fun applySegLink(hiTxt: String?, loTxt: String, n: Int?) {
        segApplyLink?.invoke(hiTxt, loTxt, n)
    }



    // 品种归一 = 大写 + 天然气别名；A/H 传输归一在 MktData.tencentSymbol。
    private fun normSym(s: String): String = MktData.canonicalSym(s)



    // ---------- 界面 ----------

    // 打孔屏 edge-to-edge（对标稿 viewport-fit=cover + safe-area-inset）：状态栏/导航栏透明，浅色主题配深色状态栏图标。
    // 真融合 = 不垫 body、改垫各页根 ScrollView(sbTop) + clipToPadding=false ⟹ 静止时头部在栏下，滚动时行从状态栏图标后穿过。
    // 纯框架 API（minSdk26，无外部依赖）。
    private fun edgeToEdge(light: Boolean) {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    (if (light) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else 0)
        }
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.setSystemBarsAppearance(
                if (light) android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS else 0,
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS)
        }
        val root = findViewById<View>(android.R.id.content)
        root.setOnApplyWindowInsetsListener { _, insets ->
            @Suppress("DEPRECATION")
            val top = insets.systemWindowInsetTop
            @Suppress("DEPRECATION")
            val bottom = insets.systemWindowInsetBottom
            sbTop = top
        body.setPadding(0, 0, 0, 0)
        for (i in 0 until body.childCount) body.getChildAt(i).setPadding(0, sbTop, 0, 0)
        val bar = findViewById<View>(R.id.tabbar)
        bar.setPadding(bar.paddingLeft, bar.paddingTop, bar.paddingRight, bottom)
            insets
        }
        root.requestApplyInsets()
    }

    private fun watchKeyboard() {
        val content = findViewById<View>(android.R.id.content)
        val bar = findViewById<View>(R.id.tabbar)
        content.viewTreeObserver.addOnGlobalLayoutListener {
            val r = android.graphics.Rect()
            content.getWindowVisibleDisplayFrame(r)
            val h = content.rootView.height
            bar.visibility = if (h - r.bottom > h * 0.15) View.GONE else View.VISIBLE
        }
    }

    private fun showTab(name: String) = showTab(name, ANIM_TAB, null)

    // 页面转场（对标稿 pgIn/pgR/pgL）：Tab 淡入 + 上浮 8px/220ms/ease-out；自选进 → 右进 48px、行情返回 → 左进 48px，
    // 260ms/cubic-bezier(.32,.72,.35,1)；插值器见 res/interpolator。
    fun showTab(name: String, anim: Int, activeTab: String? = null) {
        tab = activeTab ?: name
        // 步长阈值：分段页的笔数与爆仓价都要用 ⟹ 每次进计算页取一次（行情屏可能已换品种）。
        if (name == "calc" && ::mktPanel.isInitialized) loadStepThr()
        // 离开行情页（返回键/‹/切 Tab 全走这里）：丢弃未确认的根数与周期，还原成已确认默认（纯状态，不发请求）。
        if (name != "mkt" && ::mktPanel.isInitialized && body.indexOfChild(mktPage) >= 0) {
            mktPanel.onLeave()
        }
        body.removeAllViews()
        val v = when (name) {
            "mkt" -> mktPage
            "setup" -> settingsPage
            "fav" -> favPage

            else -> segPage
        }
        body.addView(v)
        // 分段吸筹按品种存 ⟹ 每次进这一页先对一次品种（行情屏可能已经换过）。
        if (name == "calc") segRebind?.invoke()   // 见上：进页面即按品种对一次
        if (name == "mkt" || name == "calc" || name == "setup") paintStaticCardShadows()
        v.setPadding(0, sbTop, 0, 0) // 真融合：换入页垫静止位，clipToPadding=false 放行滚动穿越
        playPageAnim(v, anim)
        paintTabs()
        // 距离重试环随自选页显隐（离开即清 FAVRetry）。
        if (::favPanel.isInitialized) {
            if (name == "fav") favPanel.onShow() else favPanel.onHide()
        }
    }


    private fun playPageAnim(v: View, anim: Int) {
        v.animate().cancel()
        val d = resources.displayMetrics.density
        v.translationX = 0f
        v.translationY = 0f
        when (anim) {
            ANIM_FROM_R -> {
                v.alpha = 0f
                v.translationX = 48f * d
                v.animate().alpha(1f).translationX(0f)
                    .setDuration(260).setInterpolator(pgBezier).start()
            }
            ANIM_FROM_L -> {
                v.alpha = 0f
                v.translationX = -48f * d
                v.animate().alpha(1f).translationX(0f)
                    .setDuration(260).setInterpolator(pgBezier).start()
            }
            else -> {
                v.alpha = 0f
                v.translationY = 8f * d
                v.animate().alpha(1f).translationY(0f)
                    .setDuration(220).setInterpolator(pgEaseOut).start()
            }
        }
    }

    private fun motionEnabled(): Boolean =
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                android.animation.ValueAnimator.getDurationScale() > 0f
            } else {
                true
            }
        } catch (_: Throwable) { true }


    /** 底栏：选中 = tab_pill 药丸底（colorAccentSoft）+ accent 字 + BOLD，未选 = 无底 + faint 字；药丸几何全在 XML。
     *  字重 600 是 API 28+ ⟹ minSdk 26 下退化为 Typeface.BOLD；标签字号保持 fs_title(16sp)，勿加运行期覆盖。
     */
    private fun paintTabs() {
        val accent = attrColor("colorAccentText")
        val faint = attrColor("colorFaint")
        fun set(l: TextView, b: View, key: String, sel: Int) {
            val on = tab == key
            l.setTextColor(if (on) sel else faint)
            l.setTypeface(null, if (on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            // 选中 = 药丸 drawable（主题化，吃 colorAccentSoft）；未选 = 清底（0 = 无背景）
            b.setBackgroundResource(if (on) R.drawable.tab_pill else 0)
        }
        set(tabFavLabel, tabFavBar, "fav", accent)
        set(tabMktLabel, tabMktBar, "mkt", accent)
        set(tabCalcLabel, tabCalcBar, "calc", accent)
        set(tabSetupLabel, tabSetupBar, "setup", accent)
    }

    /** 主题三段两态：选中 = 抬起药丸 seg_sel + elev_1 + ink 字 + 600，未选 = seg_unsel + sub 字 + 400；按压只转字色
     *  （ColorStateList 表达，不换 drawable）。抬升只能在此设：drawable 画不了阴影，而「哪段是选中」只有这里知道。
     *  ⚠ 背景/字色/字重/抬升四件只有本函数一处主人（XML 里三个 Button 不再写死）。
     *  ⚠ themeFollow/Light/Dark 声明成 View，强转 Button 只在这一处 ⟹ 改 XML 类型会 ClassCastException。
     */
    private fun paintThemeSeg() {
        val pairs = listOf(themeFollow to "follow", themeLight to "light", themeDark to "dark")
        val ink = attrColor("colorInk")
        val inkSub = attrColor("colorSub")
        val elev1 = resources.getDimension(R.dimen.elev_1)
        for ((v, m) in pairs) {
            val btn = v as android.widget.Button
            val on = mode == m
            btn.setBackgroundResource(if (on) R.drawable.seg_sel else R.drawable.seg_unsel)
            // 常态 = 选中 ink / 未选 inkSub；按压两者都转 ink
            val rest = if (on) ink else inkSub
            btn.setTextColor(android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                intArrayOf(ink, rest)))
            btn.setTypeface(if (on) resources.getFont(R.font.inter_semibold) else null,
                            android.graphics.Typeface.NORMAL)  // minSdk 26 ⟹ create(family,600) 属 API 28+，取 600 面字体资源 res/font/inter_semibold.ttf
            btn.elevation = if (on) elev1 else 0f
        }
    }

    private fun setMode(m: String) {
        mode = m
        try { // 写失败只降级为「本次会话内生效」，不崩
            prefs().edit().putString("theme", m).apply()
        } catch (_: Exception) {
        }
        recreate()
    }






    // ══ 开关轨道颜色过渡 ══════════════════════════════════════════════════════════════════════
    // switch_track.xml 是 selector，状态一变就瞬时跳色，滑块位置却有动画 ⟹ 观感是「钮在滑、轨道已换完」。
    // 做法：切换瞬间用 ValueAnimator + ArgbEvaluator 临时接管 trackDrawable，动画一结束立刻交回 selector（不复制色值）。
    // ⚠ 终态/按压态仍归 selector，不许第二份插值逻辑；动画缩放=0 ⟹ 一帧到位；连点先解除接管再 cancel、从当前帧起播。

    private fun switchTrackState(sw: android.widget.Switch): SwitchTrackState =
        switchTrackStates.getOrPut(sw) { SwitchTrackState() }

    /** 轨道两态终色（底, 描边）：与 `drawable/switch_track.xml` 逐 token 对齐，只读 token、不写字面量。 */
    private fun switchTrackTarget(on: Boolean): Pair<Int, Int> =
        if (on) attrColor("colorAccentFill") to attrColor("colorOnPrimary")
        else attrColor("colorTrackOff") to attrColor("colorControlOutline")

    /** 过渡期用的临时轨道：形状/圆角/描边宽度与 `switch_track.xml` 一致（胶囊 = 半高、1dp 描边）。 */
    private fun switchTrackDrawable(
        sw: android.widget.Switch, bg: Int, strokeColor: Int
    ): android.graphics.drawable.GradientDrawable {
        val density = resources.displayMetrics.density
        val h = if (sw.height > 0) sw.height else (26 * density).toInt()   // 兜底 = layout 的 26dp
        return android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = h / 2f
            setColor(bg)
            setStroke((1 * density).toInt().coerceAtLeast(1), strokeColor)
        }
    }

    /** 交回 selector 并显式灌状态（`setTrackResource` 不触发 `drawableStateChanged`，必须补 `setState`）。 */
    private fun restoreSwitchTrack(sw: android.widget.Switch) {
        sw.setTrackResource(R.drawable.switch_track)
        sw.trackDrawable?.setState(sw.drawableState)
    }

    /** 轨道颜色过渡（180ms / pgEaseOut / ArgbEvaluator），供行情页 mkt_sup_skip 使用。
     *  motion 关或首帧门未开 ⟹ 一帧到位并交回 selector；连点反向 ⟹ 从当前帧颜色起播（state 每帧记账）。
     */
    fun animateSwitchTrack(sw: android.widget.Switch, on: Boolean) {
        val st = switchTrackState(sw)
        st.anim?.let { old -> st.anim = null; old.cancel() }   // 先解除接管：被 cancel 的 end 回调据此早退
        val (toBg, toStroke) = switchTrackTarget(on)
        if (!motionEnabled() || !st.ready) {
            // 系统关动画/首帧门未开 ⟹ 一帧到位，不残留中间色。
            st.bg = toBg
            st.stroke = toStroke
            restoreSwitchTrack(sw)
            return
        }
        val (offBg, offStroke) = switchTrackTarget(!on)
        // 起点：中途反向时用**当前帧**颜色；否则用另一端终色（第一次切换时 st.bg 还是 0）。
        val fromBg = if (st.bg != 0) st.bg else offBg
        val fromStroke = if (st.stroke != 0) st.stroke else offStroke
        val argb = android.animation.ArgbEvaluator()
        val anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180L
            interpolator = pgEaseOut
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                st.bg = argb.evaluate(t, fromBg, toBg) as Int
                st.stroke = argb.evaluate(t, fromStroke, toStroke) as Int
                sw.setTrackDrawable(switchTrackDrawable(sw, st.bg, st.stroke))
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    if (st.anim !== a) return       // 快速连点：已被下一次切换接管，不许还原
                    st.anim = null
                    st.bg = toBg
                    st.stroke = toStroke
                    restoreSwitchTrack(sw)          // 交回 selector（终态 + 按压态）
                }
            })
        }
        st.anim = anim
        anim.start()
    }

    /** 首帧门：冷启动/恢复态不播过渡（否则恢复的开态会演一遍「灰→蓝」）；在 `sw.post{}` 里调，交回 selector + 清记账 + ready=true。 */
    fun prepareSwitchTrack(sw: android.widget.Switch) {
        val st = switchTrackState(sw)
        st.anim?.let { old -> st.anim = null; old.cancel() }
        st.bg = 0
        st.stroke = 0
        restoreSwitchTrack(sw)
        st.ready = true
    }

    fun hideKeyboard(v: View) {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(v.windowToken, 0)
        v.clearFocus()
    }


    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("tab", tab)




    }

    // FX 与定时刷新只在 Activity 前台时跑。
    override fun onResume() {
        super.onResume()
        MktData.FX.ensure(this)
        autoPullOn = true
        uiHandler.removeCallbacks(autoPullTick)
        if (lastAutoPullAt == 0L) lastAutoPullAt = System.currentTimeMillis()
        val overdue = System.currentTimeMillis() - lastAutoPullAt >= AUTOPULL_MS
        uiHandler.postDelayed(autoPullTick, if (overdue) 0L else AUTOPULL_MS)
    }

    /** 摘掉下一次周期 tick；在飞与已排队的工作允许跑完。 */
    override fun onPause() {
        super.onPause()
        saveSegOnPause?.invoke()   // 分段吸筹页：离开前把五格输入 + 分配方式存盘
        MktSuggest.cancelPendingNameLookups()
        autoPullOn = false
        uiHandler.removeCallbacks(autoPullTick)
    }

    override fun onDestroy() {
        if (::favPanel.isInitialized) favPanel.onDestroy()
        MktSuggest.cancelPendingNameLookups()
        super.onDestroy()
    }

    // ---------- ⑦ 返回键分发（稿 OnBackPressedDispatcher 语义，内置同构微型版） ----------
    // 不引 androidx.activity（要改 gradle.properties）：onBackPressed() → 首个 enabled 回调，无回调走系统默认 finish。
    open class OnBackPressedCallback(open val enabled: Boolean) {
        open fun handleOnBackPressed() {}
    }

    class OnBackPressedDispatcher {
        private val callbacks = mutableListOf<OnBackPressedCallback>()
        fun addCallback(callback: OnBackPressedCallback) {
            callbacks.add(callback)
        }
        fun hasEnabledCallbacks(): Boolean = callbacks.any { it.enabled }
        fun handleOnBackPressed() {
            callbacks.lastOrNull { it.enabled }?.handleOnBackPressed()
        }
    }

    private val onBackPressedDispatcher = OnBackPressedDispatcher()

    // 稿⑦:回调常驻(在 onCreate 注册)——行情详情可见时拦回自选列表,根 Tab 走默认 finish()
    override fun onBackPressed() {
        if (onBackPressedDispatcher.hasEnabledCallbacks()) {
            onBackPressedDispatcher.handleOnBackPressed()
        } else {
            super.onBackPressed()
        }
    }


    override fun onCreate(savedInstanceState: Bundle?) {
        // 全局未捕获异常落一份堆栈到 files/crash.txt，同时照旧交给系统处理（弹窗 + 退出，行为不变）。
        // 读：`adb shell cat /data/data/cn.gridcalc.gridcalc/files/crash.txt`
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { th, ex ->
            try {
                val sb = StringBuilder()
                sb.append("时间: ").append(java.util.Date()).append("\n")
                sb.append("线程: ").append(th.name).append("\n\n")
                sb.append(ex.stackTraceToString())
                java.io.File(filesDir, "crash.txt").writeText(sb.toString())
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(th, ex)
        }
        mode = loadMode()
        val actual = when (mode) {
            "dark" -> "dark"
            "light" -> "light"
            else -> {
                val night = (resources.configuration.uiMode and
                        Configuration.UI_MODE_NIGHT_MASK) ==
                        Configuration.UI_MODE_NIGHT_YES
                if (night) "dark" else "light"
            }
        }
        setTheme(if (actual == "dark") R.style.Theme_GridCalc_Dark
        else R.style.Theme_GridCalc_Light)
        super.onCreate(savedInstanceState)
        // 「跳过第一支撑」必须在 setContentView **之前**恢复：保证首帧 MktView.onDraw 经 MktPanel 拿到正确模式
        //  （MktView 自身不读 SP）；读取异常由 SupSkip.restore 内吞掉并回落默认关。
        SupSkip.restore(this)
        setContentView(R.layout.activity_main)

        edgeToEdge(actual != "dark")

        body = findViewById(R.id.body)
        val inf = LayoutInflater.from(this)
        // 必须在两个 Panel 构造之前 attach：MktSuggest.favName 是同步函数，自选行首帧就读它（APK 内 raw，不联网，失败回落显示代码）。
        UsNames.attach(this)

        segPage = inf.inflate(R.layout.page_seg, body, false)
        // ⚠ 页面挂载不放进 bindSegRush —— 那是分段页自己的业务绑定，导航不属于它。
        settingsPage = inf.inflate(R.layout.page_settings, body, false)
        mktPage = inf.inflate(R.layout.page_mkt, body, false)
        // 版本号从 PackageInfo 取，不写死（两份真相必然漂移）：发版只改 build.gradle.kts 一处。
        val aboutV = settingsPage.findViewById<android.widget.TextView>(R.id.about_version)
        val pkgInfo = try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0L))
            } else { @Suppress("DEPRECATION") packageManager.getPackageInfo(packageName, 0) }
        } catch (e: Exception) { android.util.Log.w("LP", "about version failed: $e"); null }
        // 关于页只留 versionName（versionCode 括号已去掉）。
        val vn = pkgInfo?.versionName
        aboutV?.text = "网格罗盘" + (vn?.let { " v$it" } ?: "")
        mktPanel = MktPanel(this, mktPage)
        favPage = inf.inflate(R.layout.page_fav, body, false)
        favPanel = FavPanel(this, favPage, mktPanel) { s, _ ->
            mktPanel.setSym(s)
            // 打开行情详情时复位自选页滚动（静止位要回到垫高位）；Tab 往返不复位。
            (favPage as? android.widget.ScrollView)?.scrollTo(0, 0)
            // 高亮跟内容：勿再传第三参（activeTab）钉住它 —— 否则会出现「行情的内容 + 自选的高亮」。
            // 两条路（进详情 / 返回自选）都由 showTab 决定 tab，不再有例外。
            showTab("mkt", ANIM_FROM_R)
            (mktPage as? android.widget.ScrollView)?.scrollTo(0, 0)
            // 重进同一品种不靠无条件强制刷新：新鲜度由 MktData.cacheOlderThanDaily 对 MktCache 快照判定 ——
            // 缓存已新 ⟹ 零 K 线请求；有更新的日线批次 ⟹ 先渲染缓存再后台刷新重绘（/info 滞后由 LastDaily 对账）。
            mktPanel.mkLoad()
        }
        // 出网口归属：统一轮正在拉同一 品种+周期 时，行情页等这一轮，不开第二口。
        mktPanel.unifiedStateProvider = { s, tf -> favPanel.roundState(s, tf) }
        mktPanel.onFavChanged = { favPanel.repaint() }
        // 点▾确认 = 提交距离窗口 + 重刷自选距离 + 收菜单（收菜单在 MktPanel 内）。
        // 只刷刚确认的那一个品种：窗口按品种存（gridcalc_win_v1[s]）⟹ 其余行 key 不变、缓存照旧命中；
        // 全量刷会让 8~10 行 key 同变、各发一次请求（旧全局窗口时代的老毛病）。sym 空 ⟹ 不刷、零请求。
        mktPanel.onDistCommitted = { sym ->
            if (sym.isNotEmpty()) favPanel.refreshFavDist(only = setOf(sym))
        }
        // 行情页取到新 K 线 → 自选页按这一批重算那一行（零新增请求，复用层吃 LastChart）；否则两屏间没有数据事件。
        mktPanel.onChartReady = { sym ->
            if (::favPanel.isInitialized) favPanel.onMarketChartReady(sym)
        }
        // 「跳过第一支撑」拨动 → 自选页只按该品种的新模式重算这一行距支撑。
        // ⚠ 零网络：只走 FavDist.recomputeFresh → MktData.readOnly，不碰 MktData.acquire、不新增取数入口。
        mktPanel.onSupSkipChanged = { sym ->
            if (::favPanel.isInitialized) favPanel.onSupSkipChanged(sym)
        }

        // 稿⑦ 返回键：仅行情详情可见时拦回自选列表，根 Tab 默认 finish()
        onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 候选层是临时 UI，返回键先关它（连带软键盘），别越过它直接 finish()。
                if (favPanel.onBackPressedSug()) return
                // 计算 Tab 是根页之一 ⟹ 按根 Tab 口径：行情详情回自选，其余 finish()。
                if (body.indexOfChild(mktPage) >= 0) showTab("fav", ANIM_FROM_L)
                else finish()
            }
        })

        tabFav = findViewById(R.id.tab_fav)

        tabMkt = findViewById(R.id.tab_mkt)
        tabCalc = findViewById(R.id.tab_calc)
        tabSetup = findViewById(R.id.tab_setup)
        tabCalcLabel = findViewById(R.id.tab_calc_label)
        tabSetupLabel = findViewById(R.id.tab_setup_label)
        tabFavLabel = findViewById(R.id.tab_fav_label)
        tabMktLabel = findViewById(R.id.tab_mkt_label)
        tabFavBar = findViewById(R.id.tab_fav_bar)
        tabMktBar = findViewById(R.id.tab_mkt_bar)
        tabCalcBar = findViewById(R.id.tab_calc_bar)
        tabSetupBar = findViewById(R.id.tab_setup_bar)
        // 第 4 个 tab「行情」：稿 go('quote') = 进入上次查看的品种 —— mktPage 常驻、内部保留品种与周期，
        // 直接 showTab("mkt") 即是「上次那个」；首次启动用它自己的默认品种。
        tabMkt.setOnClickListener { showTab("mkt", ANIM_FROM_L) }
        tabCalc.setOnClickListener {
            // 计算 Tab 只有一个页面：点它就是分段吸筹页，没有「回入口页」这一跳。
            showTab("calc")
        }
        tabSetup.setOnClickListener { showTab("setup") }
        tabFav.setOnClickListener { showTab("fav") }


        bindSegRush()

        themeFollow = settingsPage.findViewById(R.id.theme_follow)
        themeLight = settingsPage.findViewById(R.id.theme_light)
        themeDark = settingsPage.findViewById(R.id.theme_dark)
        themeFollow.setOnClickListener { setMode("follow") }
        themeLight.setOnClickListener { setMode("light") }
        themeDark.setOnClickListener { setMode("dark") }
        paintThemeSeg()





        watchKeyboard()
        // 汇率：App 打开取一次；异步到达 → 行情页说明行 + 图表重画
        MktData.FX.onReady = {
            runOnUiThread {
                if (::mktPanel.isInitialized) mktPanel.fxArrived()
            }
        }
        MktData.FX.ensure(this)
        // 旧存档的 mkt 归一到 fav（行情 Tab 早已删除）
        val startTab = savedInstanceState?.getString("tab")?.takeIf {
            it == "fav" || it == "calc" || it == "setup"
        } ?: "fav"


        // 视图绑定后再恢复：只恢复状态；网络由下面第一轮统一拉取负责，行情页与自选不重复拉同一品种。
        val lastM = mktPanel.lastSymPersisted()
        if (lastM.isNotEmpty()) {
            mktPanel.setSym(lastM)
            mktPanel.mkLoad(allowNetwork = false)
            if (MktData.symType(lastM) != "unsupported") {
                coldStartMktTarget = mktPanel.unifiedTarget()
            }
        }
        showTab(startTab)
        // 自选与当前行情只载一次；之后靠前台定时器。
        uiHandler.post { autoPull() }
    }
    // ── 分段吸筹 ──────────────────────────────────────────────────────────────
    /** 分段吸筹绑定的品种 = 行情屏当前品种（与 [curCalcSym] 同一口径；空 = 还没看过行情）。 */
    private fun segBoundSym(): String = try {
        normSym(curCalcSym())
    } catch (_: Throwable) {
        ""
    }

    /**
     * 把分段吸筹卡接上：输入框 + 4 档分配方式 + 生成按钮 + 结果表；算法全在 [SegRush.plan]，这里只取数/格式化/铺行。
     * 故意没有：手续费、最小下单量、数量步长取整、真实下单（混进去会把「参数与结果自洽」那套闸搅乱）。
     * 落盘见 [saveState] / [saveSnap]，按品种分开存（[SegStore]）。
     */
    private fun bindSegRush() {
        val hi = segPage.findViewById<EditText>(R.id.seg_hi)
        val lo = segPage.findViewById<EditText>(R.id.seg_lo)
        val nIn = segPage.findViewById<EditText>(R.id.seg_n)
        val totalIn = segPage.findViewById<EditText>(R.id.seg_total)
        val levIn = segPage.findViewById<EditText>(R.id.seg_lev)
        val stats = segPage.findViewById<View>(R.id.seg_stats)
        val statMargin = segPage.findViewById<TextView>(R.id.seg_stat_margin)
        val statNotional = segPage.findViewById<TextView>(R.id.seg_stat_notional)
        val statLiq = segPage.findViewById<TextView>(R.id.seg_stat_liq)
        val statQty = segPage.findViewById<TextView>(R.id.seg_stat_qty)
        val head = segPage.findViewById<View>(R.id.seg_head)
        val goLong = segPage.findViewById<Button>(R.id.seg_go_long)
        val goShort = segPage.findViewById<Button>(R.id.seg_go_short)
        val sum = segPage.findViewById<TextView>(R.id.seg_sum)
        val hint = segPage.findViewById<TextView>(R.id.seg_hint)
        val modeHint = segPage.findViewById<TextView>(R.id.seg_mode_hint)
        val rowsBox = segPage.findViewById<LinearLayout>(R.id.seg_rows)
        val subtitle = segPage.findViewById<TextView>(R.id.seg_subtitle)

        // ── 品种绑定：数据按**交易品种**分开存（[SegStore]），绑的就是行情屏当前品种。
        // 旧全局键在这里一次性迁移到 mkt_last_sym 名下，失败不挡功能。
        try { SegStore.migrateLegacy(prefs()) } catch (_: Throwable) { }
        var boundSym = segBoundSym()
        fun savedSeg(): Map<String, String> = SegStore.load(prefs(), boundSym)

        // 方向按品种存；缺键 ⟹ 默认做多。
        var side = savedSeg()[SegStore.FIELD_SIDE]
            ?.let { n -> SegSide.values().firstOrNull { it.name == n } }
            ?: SegSide.LONG

        /** 副标题第一行写清本页数据属于哪个品种：换品种会整份换参数，不写出来就像「数据凭空变了」。 */
        fun segSymLabel(sym: String) {
            subtitle.text = (if (sym.isEmpty())
                "未绑定品种 · 行情页选一个品种后，本页参数会记到它名下"
            else "品种 " + sym + " · 本页参数按品种分别保存") +
                "\n区间内自动拆成多笔限价" +
                (if (side == SegSide.LONG) "买单" else "卖单") +
                "，各笔数量按下方分配方式拆分" +
                (if (side == SegSide.SHORT) "\n做空暂不联动行情价格，区间请手动填写" else "")
        }
        segSymLabel(boundSym)

        val tabs = listOf(
            R.id.seg_mode_0 to SegMode.FIXED,
            R.id.seg_mode_1 to SegMode.LADDER,
            R.id.seg_mode_2 to SegMode.FADE,
            R.id.seg_mode_3 to SegMode.RANDOM
        ).map { (id, m) -> segPage.findViewById<TextView>(id) to m }

        // 默认档「递增」，但先读 SP：本品种上次选的那一档优先（[SegStore]，见 [saveSegOnPause]）。
        var mode = savedSeg()[SegStore.FIELD_MODE]
            ?.let { n -> SegMode.values().firstOrNull { it.name == n } }
            ?: SegMode.LADDER

        /** 数量精度全品种统一 3 位：原先 2 位是照 SK海力士合约定的，黄金按币安 0.001 截断才对得上确认页。
         *  保留函数形态，让 [rebindSeg] 换品种时口径仍只在这一处。
         */
        fun qtyDp(): Int = qtyDecimalsOf(boundSym)

        fun paint() {
            for ((v, m) in tabs) {
                val on = m == mode
                v.setBackgroundResource(if (on) R.drawable.seg_sel else R.drawable.seg_unsel)
                v.setTextColor(attrColor(if (on) "colorInk" else "colorFaint"))
            }
            // 表述锚在「价格」上，不用「递增/递减」自证：表里价格由高到低，要说清越跌买多还是买少。
            modeHint.text = when (mode) {
                SegMode.FIXED -> "每笔数量相同：总数量 ÷ 笔数"
                SegMode.LADDER -> if (side == SegSide.LONG)
                    "越跌买得越多：最低价那笔最大，均价被压得更低"
                else "越涨卖得越多：最高价那笔最大，均价被抬得更高"
                SegMode.FADE -> if (side == SegSide.LONG)
                    "越跌买得越少：最高价那笔最大，均价被抬得更高"
                else "越涨卖得越少：最低价那笔最大，均价被压得更低"
                SegMode.RANDOM -> "每笔数量随机，总量不变"
            }
        }

        fun numOf(et: EditText): Double =
            et.text.toString().replace(",", "").trim().toDoubleOrNull() ?: 0.0

        fun countOf(): Int = nIn.text.toString().replace(",", "").trim().toIntOrNull() ?: 0
        /** 上限手填 ⟹ 笔数要等上限填好才有；不补算 [SegRush.check] 会报「笔数要在 2–50 笔（当前 0）」。
         *  口径与 [autoGridN] 同源。只在笔数格空着时写；阈值必须取本页品种的（[stepThrSym]）——拿不到宁可留空，
         *  也不写一个看着像对的错数。
         */
        fun tryAutoSegN() {
            if (countOf() != 0) return              // 已手填 / 已算好 ⟹ 不动
            val h = numOf(hi)
            val l = numOf(lo)
            if (h <= 0.0 || l <= 0.0 || h <= l) return
            val key = normSym(boundSym)
            if (key.isBlank() || stepThrSym != key || stepThr == null) return
            val n = autoGridN(l, h) ?: return
            nIn.setText(n.toString())
        }

        /** 杠杆框留空按 10；显式填 0 或负数不兜底，交给 check() 报错。 */
        fun leverageOf(): Double =
            if (levIn.text.toString().trim().isEmpty()) 10.0 else numOf(levIn)

        /** 把目标行滚到视口顶部附近：点生成必须有位移，否则像没反应（50 笔时结果在首屏外）。
         *  不用 requestRectangleOnScreen：目标露出一角它就判定「不用滚」。
         */
        fun scrollToView(v: View) {
            val sv = segPage.findViewById<android.widget.ScrollView>(R.id.seg_scroll) ?: return
            val pad = resources.getDimensionPixelSize(R.dimen.space_3)
            v.post {
                try {
                    // v 与 sv 的唯一子容器同级 ⟹ v.top 可以直接当滚动坐标用
                    sv.smoothScrollTo(0, (v.top - pad).coerceAtLeast(0))
                } catch (t: Throwable) {
                }
            }
        }

        /** 只负责画：方案 → 统计四格 + 汇总行 + 每笔明细。
         *  回填有两条路（[build] 重算 / 按存下的结果重放），必须画得一模一样 ⟹ 画的部分只留这一份。
         */
        fun renderPlan(plan: SegPlan, revealIt: Boolean) {
            rowsBox.removeAllViews()
            hint.visibility = View.GONE
            head.visibility = View.VISIBLE
            sum.visibility = View.VISIBLE
            // 首单/末单从这行撤掉：表里第 1 行和最后一行就是它俩，重复只是加密度。
            // 均价截到分：币安 592.6198 显示 592.61，四舍五入会给 592.62（对不上）
            sum.text = side.label + " · 共 " + plan.orders.size + " 笔 · 均价 " +
                segFixed(SegRush.truncMoney(plan.avgPrice), 2)
            stats.visibility = View.VISIBLE
            // 保证金由规模自动算出，只展示结果；不再与手填预算对照
            statMargin.setTextColor(attrColor("colorInk"))
            statMargin.text = segMoney(SegRush.truncMoney(plan.margin))
            // 总数量 = 各笔数量之和，小数位与表里那一列同一口径
            statQty.text = segFixed(plan.qtySum, plan.qtyDecimals)
            statNotional.text = segMoney(SegRush.truncMoney(plan.amountSum))
            // 杠杆 1 倍时 liqPrice 为 null ⟹ 显示「不爆仓」，不写 0.00（拿数字冒充「没有」是老毛病）。
            // ⚠ 标签「强平价」= 分段计划自己的杠杆强平价，与屏上「爆仓价」（支撑 × (1 − 阈值 × 3)）不是一回事，两个词不混用。
            // ⚠ 已知风险（本轮不改）：本格固定 2 位小数，加密品种强平价在 1e-5 量级会显示成 0.00。
            statLiq.text = plan.liqPrice?.let { segFixed(it, 2) } ?: "不爆仓"
            // 判红的风控线 = 区间下沿 与 行情页爆仓价线 里更高的那条（见 SegRush.liqBreach）：只看下沿的话，
            // 强平价站在下沿之上、还没够到判红线时不会报。行情页那条线是爆仓价线（支撑 × (1 − 阈值 × 3)），不再取第二支撑。
            // 做空镜像：涨破区间上沿才红；行情联动对做空不生效。
            val breach = liqBreachBySide(
                plan.liqPrice, plan.orders.last().price, plan.orders.first().price,
                plan.side, if (plan.side == SegSide.LONG) currentLiqLine else null
            )
            // 越线只靠这个数字变红表达，不写解释红字。
            statLiq.setTextColor(attrColor(if (breach != null) "colorRed" else "colorInk"))
            // 色块宽度 = 本笔金额 / 最大金额（递增档越往下越宽）。
            val maxAmount = plan.orders.maxOf { it.amount }
            for (o in plan.orders) rowsBox.addView(segRow(o, maxAmount, plan.qtyDecimals))
            if (revealIt) scrollToView(stats)
        }

        // ── 落盘 / 回填 ─────────────────────────────────────────────────────────
        // 回填只认 SP 里的字符串；没存过就保持 XML 默认（空），不凭空造数。键与 [saveState] 一一对应，各格独立。
        val savedNow = savedSeg()
        hi.setText(savedNow["hi"] ?: "")
        lo.setText(savedNow["lo"] ?: "")
        nIn.setText(savedNow["n"] ?: "")
        totalIn.setText(savedNow["total"] ?: "")
        levIn.setText(savedNow["lev"] ?: "")

        /** 把五格输入 + 分配方式写盘（结果另存见 [saveSnap]）。
         *  输入与结果分两个键：输入是「用户填了什么」，结果可能还没有（校验没过）⟹ 各存各的，互不牵连。
         */
        fun saveState() {
            // 写的是 boundSym 那一份：切过品种后再存，落的是当前显示的那个品种，不会顶掉上一品种的存档。
            SegStore.save(
                prefs(), boundSym, mapOf(
                    "hi" to hi.text.toString().trim(),
                    "lo" to lo.text.toString().trim(),
                    "n" to nIn.text.toString().trim(),
                    "total" to totalIn.text.toString().trim(),
                    "lev" to levIn.text.toString().trim(),
                    SegStore.FIELD_MODE to mode.name,
                    SegStore.FIELD_SIDE to side.name
                )
            )
        }
        saveSegOnPause = { saveState() }

        /** 五格输入的当前值（顺序固定：上限/下限/笔数/规模/杠杆）。存储与比对共用同一套写法。 */
        fun inputSignature(): List<String> =
            listOf(hi, lo, nIn, totalIn, levIn).map { it.text.toString().trim() }

        /** 结果快照：整份方案（每笔序号/限价/金额/数量 + 四个汇总）序列化进 SP，连同当时的输入；输入对得上就原样重放。
         *  只存输入靠重算的话，「随机」档会重摇一遍，与屏上上次看到的数不同。
         */
        fun saveSnap(plan: SegPlan) {
            val o = org.json.JSONObject()
            o.put("in", org.json.JSONArray(inputSignature()))
            o.put("mode", mode.name)
            o.put("side", side.name)
            val arr = org.json.JSONArray()
            for (x in plan.orders) {
                arr.put(
                    org.json.JSONObject()
                        .put("i", x.idx).put("p", x.price).put("a", x.amount).put("q", x.qty)
                )
            }
            o.put("orders", arr)
            o.put("amountSum", plan.amountSum)
            o.put("qtySum", plan.qtySum)
            o.put("margin", plan.margin)
            o.put("lev", plan.leverage)
            o.put("mmr", plan.mmr)
            o.put("qd", plan.qtyDecimals)
            o.put("zero", plan.zeroQtyCount)
            if (plan.liqPrice == null) o.put("liq", org.json.JSONObject.NULL)
            else o.put("liq", plan.liqPrice)
            SegStore.saveSnap(prefs(), boundSym, o.toString())
        }

        /** 读回上次的结果快照：只有「存的输入 + 分配方式 + 数量精度」与屏上逐字相同才认。
         *  不认（改过某格、换过方式）就走 [build] 重算 —— 否则屏上是旧数、输入是新数，参数与结果不自洽。
         *  任何解析异常一律当没有快照（宁重算，不崩、不拿半份旧表充数）。
         */
        fun readSnap(): SegPlan? {
            val s = SegStore.loadSnap(prefs(), boundSym) ?: return null
            try {
                val o = org.json.JSONObject(s)
                if (o.getString("mode") != mode.name) return null
                if (o.optString("side", SegSide.LONG.name) != side.name) return null
                // 精度规则变了时旧快照的均价/保证金还是老口径，不能原样重放 ⟹ 判 invalid 让 build() 重算；快照本身不删。
                if (o.optInt("qd", 2) != qtyDp()) return null
                val ins = o.getJSONArray("in")
                val cur = inputSignature()
                if (ins.length() != cur.size) return null
                for (i in cur.indices) if (ins.getString(i) != cur[i]) return null
                val arr = o.getJSONArray("orders")
                if (arr.length() == 0) return null
                val orders = (0 until arr.length()).map { i ->
                    val e = arr.getJSONObject(i)
                    SegOrder(e.getInt("i"), e.getDouble("p"), e.getDouble("a"), e.getDouble("q"))
                }
                return SegPlan(
                    side = side,
                    orders = orders,
                    amountSum = o.getDouble("amountSum"),
                    qtySum = o.getDouble("qtySum"),
                    margin = o.getDouble("margin"),
                    leverage = o.getDouble("lev"),
                    mmr = o.getDouble("mmr"),
                    liqPrice = if (o.isNull("liq")) null else o.getDouble("liq"),
                    qtyDecimals = o.getInt("qd"),
                    zeroQtyCount = o.getInt("zero")
                )
            } catch (t: Throwable) {
                return null
            }
        }

        /** 校验 → 算 → 画 → 落盘。算不出来只报原因、不写盘（屏上没有结果，就不该存结果）。 */
        fun build(revealIt: Boolean = false) {
            rowsBox.removeAllViews()
            // 上限改手填 ⟹ 笔数在这儿补一次（空着才补，用户手填的不动）。
            tryAutoSegN()
            val lev = leverageOf()
            val bad = SegRush.check(
                numOf(hi), numOf(lo), countOf(), numOf(totalIn), lev, qtyDp(), true
            )
            if (bad != null) {
                sum.visibility = View.GONE
                stats.visibility = View.GONE
                hint.text = bad
                hint.visibility = View.VISIBLE
                head.visibility = View.GONE
                if (revealIt) scrollToView(hint)
                return
            }
            val plan = SegRush.plan(
                upper = numOf(hi),
                lower = numOf(lo),
                count = countOf(),
                total = numOf(totalIn),
                mode = mode,
                leverage = lev,
                qtyDecimals = qtyDp(),
                byQuantity = true, side = side
            )
            if (plan == null) {
                // plan() 只剩一种 null：逐笔截断后总量 = 0（精度太粗）。要说清「原因 + 改哪一格」，不能只说算不出。
                sum.visibility = View.GONE
                stats.visibility = View.GONE
                hint.text = "规模太小：按 " + qtyDp() + " 位小数（交易所精度）取整后一笔都挂不上，加大规模或减少笔数"
                hint.visibility = View.VISIBLE
                head.visibility = View.GONE
                if (revealIt) scrollToView(hint)
                return
            }
            renderPlan(plan, revealIt)
            saveState()
            saveSnap(plan)
        }

        for ((v, m) in tabs) {
            v.setOnClickListener {
                mode = m
                paint()
                build()
            }
        }
        for (et in listOf(hi, lo, nIn, totalIn, levIn)) {
            et.setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE ||
                    actionId == EditorInfo.IME_ACTION_UNSPECIFIED ||
                    actionId == EditorInfo.IME_ACTION_NEXT
                ) {
                    build()
                    try { hideKeyboard(v) } catch (t: Throwable) { }
                    true
                } else false
            }
        }
        fun generateWith(next: SegSide, button: View) {
            side = next
            try { hideKeyboard(button) } catch (t: Throwable) { }
            paint()
            segSymLabel(boundSym)
            // revealIt = true：点按钮一定把结果（或报错）滚进视口，否则像「没反应」
            build(revealIt = true)
            saveState()   // 生成即存：退出再进来数据还在
        }
        goLong.setOnClickListener { generateWith(SegSide.LONG, it) }
        goShort.setOnClickListener { generateWith(SegSide.SHORT, it) }
        /** 换品种：先把屏上这一份存进**旧**品种，再读**新**品种那一份（五格 + 分配方式 + 结果快照）。
         *  新品种没存档时清空五格并收起结果表 —— 让上一品种的价格留在屏上冒充新品种，就是那个 bug。
         */
        fun rebindSeg(sym: String) {
            if (sym == boundSym) return
            saveState()                    // 旧品种：屏上这一份就是它的
            boundSym = sym
            val st = SegStore.load(prefs(), sym)
            hi.setText(st["hi"] ?: "")
            lo.setText(st["lo"] ?: "")
            nIn.setText(st["n"] ?: "")
            totalIn.setText(st["total"] ?: "")
            levIn.setText(st["lev"] ?: "")
            mode = st[SegStore.FIELD_MODE]
                ?.let { n -> SegMode.values().firstOrNull { it.name == n } }
                ?: SegMode.LADDER
            side = st[SegStore.FIELD_SIDE]
                ?.let { n -> SegSide.values().firstOrNull { it.name == n } }
                ?: SegSide.LONG
            paint()
            segSymLabel(sym)
            val snap = readSnap()
            when {
                snap != null -> renderPlan(snap, false)
                // 五格全空 ⟹ 这个品种还没存过参数，此时不该拿「区间上限必须大于下限」当空态
                listOf(hi, lo, nIn, totalIn, levIn)
                    .all { it.text.toString().trim().isEmpty() } -> {
                    rowsBox.removeAllViews()
                    stats.visibility = View.GONE
                    head.visibility = View.GONE
                    hint.visibility = View.GONE
                    sum.text = "该品种还没有分段参数：填好五格点「做多」或「做空」" +
                        (if (side == SegSide.LONG) "，或在行情页选它点「确认」自动带入下限" else "")
                    sum.visibility = View.VISIBLE
                }
                else -> build()
            }
        }
        segRebind = { rebindSeg(segBoundSym()) }


        segApplyLink = { hiTxt, loTxt, nV ->
            // 做空先不显示、不联动行情价格（写回也不做）。
            if (side != SegSide.SHORT) {
                rebindSeg(segBoundSym())   // 行情页刚确认的品种：先换到它那一份，再写联动值
                // 上限手填 ⟹ hiTxt 为 null 时不碰用户手填的上限。
                hiTxt?.let { hi.setText(it) }
                lo.setText(loTxt)
                if (nV != null) nIn.setText(nV.toString())
                build()
            }
        }
        // 区间上限（用户手填）的读出口：行情联动时用它算笔数，不写它。
        segHiReader = {
            val t = hi.text.toString().trim().replace(",", "").replace(" ", "")
            if (t.isEmpty()) null else t.toDoubleOrNull()
        }
        // 阈值晚到时也能补上笔数 —— 钩子由本页装上（闭包里有 hi/lo/nIn）。
        segAutoNFill = { tryAutoSegN(); build() }
        paint()
        // 回填：输入已从 SP 读回；能对上快照就原样重放（随机档不重摇），对不上才按当前输入重算。
        val snap = readSnap()
        if (snap != null) renderPlan(snap, false) else build()
    }

    /** 结果表一行：笔号 / 限价 / 金额 / 数量。列宽权重与 XML 表头的 0.5 / 1.4 / 1.2 / 1.4 逐格对应。
     *  结构 = FrameLayout：底层色块（右对齐、宽度 ∝ amount/maxAmount）+ 上层四列文字；宽度要在 onLayout 后
     *  才知道 ⟹ 用 post 设一次（行每次 build() 重建，不存在复用残留）。
     */
    private fun segRow(o: SegOrder, maxAmount: Double, qtyDecimals: Int = 4): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        // 行高 32dp + 上下各 8dp：行间距是这张表主要的呼吸来源，色块也跟着长高、台阶更好认。
        val pad = resources.getDimensionPixelSize(R.dimen.space_2)
        // 左右留 space_2：色块不顶到数字右边框，数字与色块之间留一段呼吸
        row.setPadding(0, pad, resources.getDimensionPixelSize(R.dimen.space_2), pad)
        row.minimumHeight = resources.getDimensionPixelSize(R.dimen.space_7)
        // 金额占比底纹：宽度 ∝ amount/maxAmount，右对齐（递增档越往下越宽）。
        val share = if (maxAmount > 0.0) (o.amount / maxAmount).toFloat().coerceIn(0f, 1f) else 0f
        // 圆角刻意给 0：相邻色块紧挨着，带圆角时接缝处会出现一串小波浪，破坏「一整片台阶」的读法。
        // 透明度分两档：白卡 18% 就够，深色卡（#1C1F27）同一档几乎看不出 ⟹ 32%。
        val night = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        row.background = SegShareDrawable(
            share = share,
            fill = if (night) 0x523D6BE0 else 0x2E3B6AE0,
            radius = 0f
        )
        // 小数位按「够用」取：限价 2 位、金额 2 位，数量跟「数量精度」走 —— 这一列必须等于交易所真能收的小数位，不能写死 4。
        val cells = listOf(
            o.idx.toString() to 0.5f,
            segFixed(o.price, 2) to 1.4f,
            segMoney(SegRush.truncMoney(o.amount)) to 1.2f,
            segFixed(o.qty, qtyDecimals) to 1.4f
        )
        for ((i, cell) in cells.withIndex()) {
            val tv = TextView(this)
            tv.text = cell.first
            tv.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, cell.second)
            tv.gravity = if (i == 0) android.view.Gravity.START else android.view.Gravity.END
            // ⚠ 必须用 PX + 已解析的 dimen：t102sp 返回 sp 数值，按 COMPLEX_UNIT_PX 塞回去等于把 12sp 当 12px 画（行字小一半）。
            tv.setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                resources.getDimensionPixelSize(if (i == 0) R.dimen.fs_micro else R.dimen.fs_note).toFloat()
            )
            tv.setTextColor(attrColor(if (i == 0) "colorFaint" else "colorInk"))
            tv.typeface = android.graphics.Typeface.MONOSPACE
            row.addView(tv)
        }

        return row
    }

    /** 卡片投影的唯一运行期主人：父链 clipChildren/clipToPadding 必须放行，否则 API 28+ 的下投影被裁掉（与 MktPanel 同口径）。 */
    private fun paintStaticCardShadows() {
        val cards = listOf(
            // 分段吸筹卡同走本函数，否则圆角卡只剩描边、浅色下没有 elev_1。
            segPage.findViewById<View>(R.id.calc_seg_card),
            // 行情屏已去卡片化，指标块**故意不登记**在这里；其它屏（设置）的卡片照旧走本函数，别把整段删了。
            settingsPage.findViewById<View>(R.id.settings_theme_card),
            settingsPage.findViewById<View>(R.id.settings_about_card)
        )
        val dark = resolve(mode) == "dark"
        val elevation = if (dark) 0f else resources.getDimension(R.dimen.elev_1)
        val radius = 12f * resources.displayMetrics.density
        for (card in cards) {
            card.post {
                var parent = card.parent
                while (parent is android.view.ViewGroup) {
                    parent.clipChildren = false
                    parent.clipToPadding = false
                    parent = parent.parent
                }
                card.outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, radius)
                    }
                }
                card.elevation = elevation
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    card.outlineAmbientShadowColor = Color.TRANSPARENT
                    card.outlineSpotShadowColor = if (dark) Color.TRANSPARENT else 0x40101828
                }
            }
        }
    }

}
// 字号只认 res/values/dimens.xml 的四档（30/21/16/12），代码里不出现裸数字字号。
// 除以 scaledDensity 而不是 density：TextView.textSize 的单位是 sp，要跟着用户字号设置缩放。
internal fun t102sp(ctx: android.content.Context, id: Int): Float =
    ctx.resources.getDimension(id) / ctx.resources.displayMetrics.scaledDensity

internal data class LiqLinePresentation(val liqLine: Double, val exceeded: Boolean)

/** 爆仓价位 = 支撑线价格 × (1 − 该品种步长阈值 × 3)（纯函数，无 Android 依赖 ⟹ 可单测）。
 *  support 可空 ⟹ 无支撑 ⟹ 无爆仓价；stepThreshold 没到/不合法（8.85% ⟹ 0.0885）⟹ 无爆仓价；
 *  s ≥ 1/3 ⟹ 算出的线 ≤ 0，不是价 ⟹ 不显示。
 */
internal fun liqLineFromSupport(support: Double?, stepThreshold: Double?): Double? {
    if (support == null || !support.isFinite() || support <= 0.0) return null
    val s = stepThreshold ?: return null
    if (!s.isFinite() || s <= 0.0 || s >= 1.0 / 3.0) return null
    return support * (1.0 - 3.0 * s)
}

/** 屏上这条线是当前行情支撑的投影，与可选的 lkCap 无关。 */
internal fun liquidationLinePresentation(
    liqNow: Double?,
    marketLiqLine: Double?
): LiqLinePresentation? {
    val liqLine = marketLiqLine ?: return null
    val liquidation = liqNow ?: return null
    if (!liqLine.isFinite() || !liquidation.isFinite()) return null
    return LiqLinePresentation(liqLine, liquidation > liqLine)
}
