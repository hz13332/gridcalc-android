package cn.gridcalc.gridcalc

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

// ---------- 行情 VPVR · 数据层（零外部依赖，HttpURLConnection+org.json） ----------
// 现役取数：**每家市场只有一条腿**（用户裁定「数据源收敛为一家」）：
//   美股 → Nasdaq（fetchNasdaq；stocks 取不到时回退 etf）；韩股 → Naver（6 位数字代码）
//   黄金/白银/大宗 → 东财（secid 见 EMID；白银 = 101.SI00Y COMEX 白银）；加密 → 币安（fetchCryptoLeg，单腿 BN）
//   A 股/港股 → 腾讯（fetchTencent，唯一源）
// tf 映射 W:1w/1W M:1M/1M Q:取 1M 后三月合成季；limit 按 K 数、Q 按 3 倍截 100；Nasdaq 按天数倒推 fromdate 后日线重采样。
// 命中一条腿即出图，不换源拼数。

data class KLine(
    val t: Long, val o: Double, val h: Double,
    val l: Double, val c: Double, val v: Double, val qv: Double,
    // 美元口径：判重标记打在每根 K 线上（首画/终画共享同批对象，打数组上会二次折算、价格越刷越小）
    var usd: Boolean = false,
)

data class VendorKs(val v: String, var k: List<KLine>)

data class Agg(val ks: List<KLine>, val src: String)

data class Profile(
    val rv: DoubleArray, val ru: DoubleArray, val rd: DoubleArray,
    val lo: Double, val hi: Double,
    val poc: Double, val vah: Double, val val_: Double,
    val sup: List<Double>,
    /**
     * ⚠ `sup` 里每个值**所在的档位号**（rv 的下标，0 = 最低档）。
     * ⚠ 支撑价取「档位下沿」= `lo + ww*i`，正落在档位边界上；绘制侧若用 `((p-lo)/step).toInt()` 反推下标，
     *   浮点误差会让边界值落到 `i-ε` ⟹ 取整成 `i-1` ⟹ 高亮柱整体下沉一档。直接带生产时的那个 i，两侧永远同一档。
     */
    val supIdx: List<Int> = emptyList(),
    /**
     * Lower-edge price of the corresponding half-volume row that invalidates this support.
     * Aligned with `sup`/`supIdx`; the visible support itself remains snapped to the valley.
     */
    val supBreakAt: List<Double> = emptyList(),
    /**
     * ⚠ 本 Profile 的「那一份 K 线」—— `lo/hi`、`rv/ru/rd`、`sup` 全部由**它**算出，绘制侧也必须画**它**；
     *   调用方（MktView）拿到的原始列表**不是**这一份。
     * ⚠ 根因：绘制集合与量程集合不同源 ⟹ 混进来的脏柱（l≤0）被画、y 坐标落到绘图区之外。
     * ⟹ 方案：把过滤后的集合随 Profile 一起交出去，过滤逻辑只存在 profileOf 一处（不许出现第二份拷贝）。
     * ⚠ 不采用「保留全部柱子 + y() 钳位」：钳位只是把越界柱贴在边界上画，既没消除不同源，又把 bug 藏起来；
     *   同源是结构性保证：lo = min(l)、hi = max(h) 就是这一份的极值 ⟹ 每一根都落在绘图区内。
     * ⚠ 不引入任何网络请求：只是多带一个引用，绘制层照旧只消费取回来的数据；退化分支（有效柱 < 3）同样遵守。
     */
    val ks: List<KLine> = emptyList(),
    /**
     * 分段吸筹口径的支撑线价：**腰斩柱的上沿** `lo + step*(row+1)`，
     * 与网格口径的 [sup]（命中档**下沿**、且已向下吸附到谷底）是两套独立的线。
     * 同一个候选序列、同一个下标来源，只是取柱子的哪一条边。
     */
    val supSegUpper: List<Double> = emptyList(),
    /** [supSegUpper] 对应的**腰斩柱**档位号（= 半量命中那一档，未吸附到谷底），供高亮该柱。 */
    val supBreakIdx: List<Int> = emptyList()
)

object MktData {
    /**
     * 行情刷新周期（毫秒）——**全 app 唯一那把尺子**（10 分钟）：前台定时拉取、内存 K 线缓存有效期、报价新鲜期、距支撑派生缓存有效期，四处全部取齐这个数。
     * ⚠ 下面几处都从**这里**取，别再各自写死一个数字（抄一份就会各自漂移）：
     *   [MktCache.TTL] / [LiveQuote.fresh] / FavDist.TTL_OK / MainActivity.AUTOPULL_MS。
     */
    const val PULL_CYCLE_MS = 10 * 60 * 1000L

    private const val UA = "Mozilla/5.0 (Linux; Android 13) GridCalc/2.2"

    /**
     * 取数档位（取数与显示分离）：240 = `aggregate()` 既有显示天花板（那里的 `takeLast(240)`）。
     * ⚠ 240 是「天花板」不是「承诺」：取更多回来也会被那道 takeLast(240) 截掉 ⟹ 本常量故意等于 240，取更大的数只会让调用方以为取到了那么多。
     * 职责划分：常规取数按本常量取满，显示按用户填的 `curN()` 切最后 N 根（MktPanel.renderAgg）。
     * ⚠ 阈值链路例外：[stepCloses] 用 [STEP_BARS]=500 单独取日线（需 401 根），显示/缓存键仍用本常量。
     */
    const val FETCH_N = 240

    /**
     * Nasdaq `historical` 单包请求窗口的**硬上限（天）**。
     * ⚠ 服务端每包最多回 ~1517 行（给更早的 fromdate 回包逐字节相同）；窗口封顶 9,300 天（季线要 100 根就是它）。
     * ⚠ 封顶不减少任何可用数据：超过 1517 行的部分服务端本来就不给。
     */
    private const val NQ_MAX_WINDOW_DAYS = 9300L

    fun symType(s: String): String {
        // ⚠ 外汇类后缀（EURUSD=X 那种）先剥掉再判，否则会掉进 stock 去打一次恒空的纳斯达克。
        var u = canonicalSym(s)
        if (u.endsWith("=X")) u = u.dropLast(2)
        if (u.isEmpty()) return ""
        // 稿序:*00Y 优先识别为商品(金银期货码 GC00Y/SI00Y 也归商品线)
        if (Regex("00Y$").containsMatchIn(u)) return "cmdty"
        if (u.contains("XAU") || u.contains("GOLD") || u.startsWith("GC=F")) return "gold"
        if (u.contains("XAG") || u.contains("SILVER") || u.startsWith("SI=F")) return "silver"
    // 市场判定：商品/贵金属 → A股/港股 → 韩股 → 加密 → 美股。A 股需带 SH/SZ/BJ 前缀；
    // 无前缀的六位数字仍按韩股解析（避免代码冲突）；港股接受纯 1–5 位代码及 HK 前缀代码，行情腿为 Tencent。
        if (Regex("""^(SH|SZ|BJ)\d{6}$""", RegexOption.IGNORE_CASE).matches(u)) return "ashare"  // A 股
        if (Regex("""^\d{6}$""").matches(u)) return "kr"            // 韩股（Naver 单源）
        if (u.matches(Regex("^HK[0-9]{1,5}$"))) return "hk"
        if (Regex("""^\d{1,5}$""").matches(u)) return "hk" // 港股（含 00700）纯数字
        // A/H 已恢复并有显式市场分类与 Tencent K 线腿；外汇/债券仍不支持：
        //   外汇没有任何源放行 ⟹ 硬搜 EURUSD 只得「无匹配」，不会掉进 crypto 白打币安；
        //   美债 TLT 是 ETF，走最后的 stock 腿，本来就不需要 bond 类型。
        if (u.endsWith("USDT") || u.endsWith("USD") || u.endsWith("USDC") ||
            u.endsWith("BTC") || u.endsWith("ETH") ||
            u.contains("/") || u.contains("-")
        ) return "crypto"
        return "stock"
    }

    /** Clear message for unsupported formats; supported A/H symbols are classified earlier. */
    fun unsupportedText(sym: String): String =
        if (canonicalSym(sym).isEmpty()) "请输入品种代码" else "该品种代码暂不支持"

    /**
     * 行情屏最后一次画出来的 K 线（跨屏共享，不为自选重复取数）：MktPanel.renderAgg 写入（已 fxify、按时间排序的 raw 价拷贝引用）；
     * FavDist 优先读它，命中则连 MktCache/MktSave 都不查，更不发网络请求。只保留最近一个品种；TTL 30 分钟，过期视为无。
     */
    object LastChart {
        @Volatile var sym: String = ""
        @Volatile var tf: String = ""
        @Volatile var ks: List<KLine> = emptyList()
        @Volatile var at: Long = 0L
        private const val TTL_MS = 30 * 60 * 1000L
        fun put(s: String, tf0: String, k: List<KLine>) {
            sym = canonicalSym(s); tf = tf0; ks = k; at = System.currentTimeMillis()
        }
        /**
         * ⚠ **必须校验周期**（用户裁定：距支撑的旧数据复用**只认同一周期**）：行情页画的周期与自选距离窗口要的周期可以不同，
         * 拿另一个周期的 K 线算出来的距支撑，就是用户报的「每次重算和之前存的相差很大」⟹ 周期对不上就当**没有**，让调用方走下一级。
         * ⚠ 根数 n **不在这里卡**（本函数本来就不收 n）：根数由下游 takeLast(n) 归一。
         */
        fun get(s: String, tf0: String): List<KLine>? {
            if (ks.isEmpty() || at <= 0) return null
            if (sym != canonicalSym(s)) return null
            if (tf != tf0) return null
            if (System.currentTimeMillis() - at > TTL_MS) return null
            return ks
        }
    }

    private fun numD(x: Any?): Double {
        val v = when (x) {
            null, JSONObject.NULL -> Double.NaN
            is Number -> x.toDouble()
            else -> x.toString().toDoubleOrNull() ?: Double.NaN
        }
        return if (v.isNaN()) 0.0 else v
    }

    private fun arrD(a: JSONArray, i: Int): Double =
        if (i < a.length()) numD(if (a.isNull(i)) null else a.get(i)) else 0.0

    private fun arrL(a: JSONArray, i: Int): Long =
        if (i < a.length()) a.optString(i, "0").toDoubleOrNull()?.toLong() ?: 0L else 0L

    // ══════════════════════════════════════════════════════════════════════════════════
    // ⚠ 全项目**唯一的出网闸**（用户硬约束：「抓取行情信息不要频繁打，不要被限流」）。
    //   本文件的 get() 是全项目唯一的 HTTP 出口（全仓 openConnection 只有一处），限流按**出口 IP** 算 ⟹ 闸只能加在出口、按 host 计。
    //   【三项，只回答"什么时候允许发"；"发什么/超时/失败怎么判"一个字都没改】
    //   ① 同 host 最小发送间隔 GAP_*：并发调用预约发车时刻 ⟹ 同 host 长期速率 ≤ 1/间隔。
    //   ② 全局并发上限 MAX_INFLIGHT。
    //   ③ 失败/空响应冷却 COOL_MS：窗内每个调用最多等 COOL_WAIT_MAX_MS（有界惩罚）。
    //   【参数】东财 400ms（≤2.5 条/秒，自选 28 品种的密集区减半）；其它 host 250ms（只挡同一瞬间多线程撞同一 host）；
    //     并发上限 4（一次刷 5 品种 ×2 腿 ≈10+ 请求必撞限流）；冷却 20s（与 [SRCBAD_SOFT_MS] 同值同源）。
    //   【闸只推迟，绝不吞请求、绝不伪造失败】冷却只体现为发车时刻被推后；真正"停打这条腿"由既有的软熔断（20s 跳腿）负责，分工不重叠。
    //   【等待有上限，且绝不碰主线程】上限 = min(5s, max(1s, 调用方 HTTP 预算的一半))；超上限放行（fail-open）：
    //     宁可放行一次，也不要让闸自己变成新的故障源；主线程直接放行，绝不让 UI 卡住。
    // ══════════════════════════════════════════════════════════════════════════════════
    private object HttpGate {
        private const val GAP_DEFAULT_MS = 250L
        private const val GAP_EM_MS = 400L
        private const val MAX_INFLIGHT = 4
        private const val COOL_MS = 20_000L
        /** 冷却窗内**每个调用**最多等多久（有界惩罚）。 */
        private const val COOL_WAIT_MAX_MS = 1500L

        private val lock = Any()
        /** lane|host → 下一次允许发车的时刻（①的预约） */
        private val nextAt = HashMap<String, Long>()
        /** lane|host → 冷却到期时刻（③失败/空响应） */
        private val coolUntil = HashMap<String, Long>()
        /** lane → 并发许可；小请求独立 lane，不与大包抢同一张票。 */
        private val permits = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.Semaphore>()

        private fun key(lane: String, host: String): String = "$lane|$host"

        private fun permitOf(lane: String): java.util.concurrent.Semaphore =
            permits.computeIfAbsent(lane) { java.util.concurrent.Semaphore(MAX_INFLIGHT) }

        private fun gapOf(host: String): Long =
            if (host.endsWith("eastmoney.com")) GAP_EM_MS else GAP_DEFAULT_MS

        /** 主线程探测。⚠ 纯 JVM 下（离线诊断脚手架）Looper 是 android.jar 的 stub 会抛 —— 按"不是主线程"处理。 */
        private fun onMainThread(): Boolean = try {
            android.os.Looper.myLooper() === android.os.Looper.getMainLooper()
        } catch (_: Throwable) {
            false
        }

        /**
         * 过闸。返回"是否持有并发许可"（供 [exit] 归还）。
         * deadline = 等待的**绝对上限**（毫秒时间戳）；到点即放行，不抛异常。
         */
        fun enter(host: String, deadline: Long, lane: String = "default"): Boolean {
            if (onMainThread()) return false
            // ① 预约发车时刻（并发调用各自拿到不同时刻 ⟹ 长期速率 ≤ 1/间隔）
            // ③ 冷却**只贡献有界的一小段等待**（COOL_WAIT_MAX_MS）：
            //    ⚠ 不能让它吃掉整个预算：冷却窗有 20s，若窗内每个调用都等到预算上限（5s），一次失败就会把整页自选（跨市场共用同一 host）拖成「每行多等 5s」——
            //    那等于用一个限流问题换一个性能问题。1.5s 足以打散"立刻重打"的洪峰，而真正"这条腿停打 20s"仍由既有的软熔断（softSrcSkip）负责，分工不重叠。
            val now = System.currentTimeMillis()
            val sendAt: Long
            val k = key(lane, host)
            synchronized(lock) {
                val coolAt = min(coolUntil[k] ?: 0L, now + COOL_WAIT_MAX_MS)
                val at = max(now, max(nextAt[k] ?: 0L, coolAt))
                nextAt[k] = at + gapOf(host)
                sendAt = at
            }
            if (sendAt > now) sleepUntil(min(sendAt, deadline))
            // ② lane 内并发上限（同样有上限，超时即放行）；/info 独立 lane 不与 K 线大包抢票
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return false
            return try {
                permitOf(lane).tryAcquire(left, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }

        fun exit(held: Boolean, lane: String = "default") {
            if (held) permitOf(lane).release()
        }

        /** ③ 冷却：记下该 lane|host 的冷却到期时刻（只往后推，不提前）。 */
        fun cool(host: String, lane: String = "default") {
            if (host.isEmpty()) return
            synchronized(lock) {
                val k = key(lane, host)
                coolUntil[k] = max(coolUntil[k] ?: 0L, System.currentTimeMillis() + COOL_MS)
            }
        }

        private fun sleepUntil(t: Long) {
            val ms = t - System.currentTimeMillis()
            if (ms <= 0) return
            try {
                Thread.sleep(ms)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    internal fun get(
        url: String, accept: String? = null, ua: String = UA, timeoutMs: Int = 0,
        origin: String? = null, referer: String? = null,
        gateLane: String = "default"
    ): String {
        // ⚠ 唯一出网闸：先过闸再发请求（只推迟发车时刻，不改任何请求内容）。闸的等待预算见下一行与 HttpGate 顶部注释。
        val host = runCatching { URL(url).host ?: "" }.getOrDefault("")
        // 闸的总等待上限：min(5s, max(1s, 调用方 HTTP 预算的一半)) —— 见 HttpGate 顶部注释
        val gateBudget = min(5000L, max(1000L, (if (timeoutMs > 0) timeoutMs else 12000) / 2L))
        val held = HttpGate.enter(host, System.currentTimeMillis() + gateBudget, gateLane)
        try {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = if (timeoutMs > 0) timeoutMs else 12000
                readTimeout = if (timeoutMs > 0) timeoutMs else 15000
                setRequestProperty("User-Agent", ua)
                if (accept != null) setRequestProperty("Accept", accept)
                // v4§7:汇率源(frankfurter/er-api)必须显式带Origin,否则网关把CORS头回成null
                if (origin != null) setRequestProperty("Origin", origin)
                if (referer != null) setRequestProperty("Referer", referer)
                instanceFollowRedirects = true
            }
            try {
                val code = c.responseCode
                if (code !in 200..299) throw Exception("http $code")
                return c.inputStream.bufferedReader(Charsets.UTF_8).readText()
            } finally {
                c.disconnect()
            }
        } catch (e: Exception) {
            // ③ 失败冷却（连接失败/超时/HTTP 非 2xx）。空响应那条不在这里 —— 由 srcSoftMark() 驱动，不重复造表。
            HttpGate.cool(host, gateLane)
            throw e
        } finally {
            HttpGate.exit(held, gateLane)
        }
    }

    // ---------- 机构目标均价（Nasdaq 官方分析师接口聚合数） ----------
    // 成功缓 5min/失败缓 30s；均价=priceTarget，家数=buy+hold+sell；空数据也按成功缓
    data class Tgt(val avg: Double, val n: Int)
    private const val TGT_MAX = 256
    private val tgtLock = Any()
    private val tgtMap = mutableMapOf<String, Triple<Tgt?, Long, Boolean>>()

    private fun trimTargetsLocked() {
        while (tgtMap.size > TGT_MAX) {
            val oldest = tgtMap.minByOrNull { it.value.second }?.key ?: return
            tgtMap.remove(oldest)
        }
    }
    fun fetchTgt(sym: String): Tgt? {
        val key = sym.trim().uppercase(Locale.US)
        if (key.isEmpty()) return null
        synchronized(tgtLock) {
            tgtMap[key]?.let { (r, t, ok) ->
                // ⚠ 这一处刻意不并进 [PULL_CYCLE_MS]：它是「分析师目标价」自己的记忆，跟行情刷新周期不是一件事（目标价一天也不动几个数）。
                if (System.currentTimeMillis() - t < (if (ok) 300_000L else 30_000L)) return r
            }
        }
        var r: Tgt? = null
        var ok: Boolean
        try {
            val s = get("https://api.nasdaq.com/api/analyst/$key/targetprice", null, UA, 10000)
            val j = JSONObject(s)
            ok = true
            val co = j.optJSONObject("data")?.optJSONObject("consensusOverview")
            val avg = co?.optDouble("priceTarget", 0.0) ?: 0.0
            if (co != null && avg > 0) {
                val n = co.optInt("buy", 0) + co.optInt("hold", 0) + co.optInt("sell", 0)
                if (n > 0) r = Tgt(avg, n)
            }
        } catch (_: Exception) {
            ok = false
        }
        synchronized(tgtLock) {
            tgtMap[key] = Triple(r, System.currentTimeMillis(), ok)
            trimTargetsLocked()
        }
        return r
    }

    // ⚠ 韩股目标价**只有一条路**：[fetchTgtKr] 真取数（Naver consensusInfo.priceTargetMean）；
    //   取不到 → null → 该行不显示（下游 v == null 分支），不拿过期快照充数；跨天失败时调用方仍可能命中「昨天缓存」（当天缓存 → 取数 → 昨天缓存）。

    /**
     * 韩股机构目标价 —— **真取数**（Naver 共识，与 K 线腿同域）。
     * ⚠ 与 [fetchTgt]（美股 Nasdaq）同语义槽位：返回**美元量纲**的均价；韩元入库即按 [FX.rateOf] 折美元，汇率取不到 ⟹ null（该行不显示），绝不拿未折算的韩元冒充美元。
     */
    fun fetchTgtKr(krCode: String): Tgt? {
        val code = krCode.trim()
        if (!Regex("^\\d{6}$").matches(code)) return null
        return try {
            val s = get(
                "https://m.stock.naver.com/api/stock/$code/integration",
                accept = "application/json", timeoutMs = 12_000,
                referer = "https://m.stock.naver.com/")
            val co = JSONObject(s).optJSONObject("consensusInfo") ?: return null
            val krw = co.optString("priceTargetMean", "")
                .replace(",", "").trim().toDoubleOrNull() ?: return null
            if (krw <= 0) return null
            val r = FX.rateOf("KRW") ?: return null
            if (!(r > 0)) return null
            Tgt(krw / r, 1)
        } catch (_: Exception) {
            null
        }
    }

    // 币:base/quote拆分(照稿子,quote兜底USDT)
    fun splitBaseQuote(sym: String): Pair<String, String> {
        val clean = sym.uppercase(Locale.US).replace(Regex("[^A-Z]"), "")
        var base = clean
        var quote = "USDT"
        for (q in listOf("USDT", "USDC", "USD")) {
            if (clean.endsWith(q)) {
                base = clean.dropLast(q.length).ifEmpty { "BTC" }
                quote = q
                break
            }
        }
        if (base.isEmpty()) base = "BTC"
        return base to quote
    }

    // 币分支参战腿：全币种只走币安（BN）单源（用户裁定「行情数据源改为一家」第二轮）⟹ 一律 listOf("BN")，取不到就如实走失败态。
    // ⚠ BN 腿自身对「非 BTC 的 USD 报价对」抛 skip（币安只有 USDT 报价对）⟹ 这类品种单源下即无源，属预期：宁可如实说没有，也不换源拼数。
    const val PIN = "BN"
    @Suppress("UNUSED_PARAMETER")
    fun cryptoLegs(sym: String): List<String> = listOf(PIN)

    // 单腿拉取(含 prep：Q 走 toQuarterly、按 t 正序截最近 n 根、不足 3 根抛错)
    // 单腿（币安）币对：日 → 1M / 周 → 1w，超时按调用方给的预算
    fun fetchCryptoLeg(v: String, sym: String, tf: String, count: Int, timeoutMs: Int = 10000): VendorKs {
        val (base, quote) = splitBaseQuote(sym)
        val n = max(5, min(100, count))
        val mq = if (tf == "Q") min(n * 3, 100) else n
        // ⚠ 加密只用币安（用户裁定「其他源全部去掉」）：本函数只有 BN 一条腿，cryptoLegs 也固定 listOf("BN")，取不到就如实走失败态，不换源拼数。
        val iv = if (tf == "W") "1w" else "1M"
        if (v != PIN) throw Exception("unknown leg $v")
        // 币安只有 USDT 报价对；裸 USD 对（BTC 除外）不存在 ⟹ 直接 skip，不白发一次请求。
        if (quote == "USD" && base != "BTC") throw Exception("skip USD")
        val a = JSONArray(get(
            "https://data-api.binance.vision/api/v3/klines?symbol=$base$quote&interval=$iv&limit=$mq",
            timeoutMs = timeoutMs))
        val ks: List<KLine> = (0 until a.length()).map { i ->
            val k = a.getJSONArray(i)
            KLine(arrL(k, 0), arrD(k, 1), arrD(k, 2), arrD(k, 3),
                arrD(k, 4), arrD(k, 5), arrD(k, 7))
        }
        if (ks.size < 3) throw Exception("行情拉取失败(网络或品种名不对)")
        val qk = if (tf == "Q") toQuarterly(ks) else ks
        val disp = qk.sortedBy { it.t }.takeLast(n)
        if (disp.size < 3) throw Exception("行情拉取失败(网络或品种名不对)")
        return VendorKs(v, disp)
    }

    /**
     * 季线聚合：按**日历季度**分桶（委托 [resampleDaily] 的 "Q" 分支）。
     * ⚠ 喂进来的**不是同一种周期**，故本函数对「已经是季线」的输入也成立（幂等：单根桶原样，只规范化 t）：
     *   加密（币安日线合成）、美股（腿内已 resample 过一遍）、韩股（Q 档取月线三月合成）、大宗/金银（klt=103 月线腿内合成）。
     * 桶键 = 季首 00:00 UTC；O 取首根、C 取末根、H/L 取区间极值、v 求和、qv 整桶置 0（不累加）。
     */
    fun toQuarterly(ks: List<KLine>): List<KLine> = resampleDaily(ks, "Q")

    // 日线按周/月/季重采样(周一为周首,自然月/季,UTC)
    fun resampleDaily(ks: List<KLine>, tf: String): List<KLine> {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val bucket = LinkedHashMap<Long, KLine>()
        for (k in ks) {
            val d = Calendar.getInstance(utc).apply { timeInMillis = k.t }
            val y = d.get(Calendar.YEAR)
            val m = d.get(Calendar.MONTH)
            val kk = Calendar.getInstance(utc).apply {
                clear()
                when (tf) {
                    "M" -> set(y, m, 1)
                    "Q" -> set(y, m / 3 * 3, 1)
                    else -> {
                        val jsDay = d.get(Calendar.DAY_OF_WEEK) - 1 // 日=0..六=6
                        val day = (jsDay + 6) % 7 // 周一起点偏移
                        set(y, m, d.get(Calendar.DAY_OF_MONTH) - day)
                    }
                }
            }.timeInMillis
            val e = bucket[kk]
            if (e != null) {
                bucket[kk] = e.copy(h = max(e.h, k.h), l = min(e.l, k.l), c = k.c, v = e.v + k.v)
            } else {
                bucket[kk] = KLine(kk, k.o, k.h, k.l, k.c, k.v, 0.0)
            }
        }
        return bucket.values.sortedBy { it.t }
    }

    private fun parseNasdaqDate(s: String): Long {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val fmts = listOf(
            java.text.SimpleDateFormat("MM/dd/yyyy", Locale.US),
            java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US),
            java.text.SimpleDateFormat("MMM dd, yyyy", Locale.US)
        )
        for (f in fmts) {
            f.timeZone = utc
            f.isLenient = false
            try {
                return f.parse(s.trim())?.time ?: 0L
            } catch (_: Exception) {
            }
        }
        return 0L
    }

    // ══════════════════ 美股实时价（同域 /info） ══════════════════
    // 美股 K 线唯一来源 /historical 只回已完成交易日 ⟹ 现价字段天生是 T-1 收盘；
    //   而源名「实时 · Nasdaq」与时段「开盘」只看腿名与当前时刻、不看数据是哪天 ⟹ 会把上一交易日收盘当实时卖。
    // ⟹ 同域 /info 的 primaryData 带当日盘中价（lastSalePrice/netChange/percentageChange/lastTradeTimestamp/isRealTime），不引入新域名；
    //   它只有 ~1.2 KB / 0.6–2.4s，比 /historical（165 KB）小两个数量级，不会让取数变慢变重。
    // 取不到就如实降级：liveQuoteOf() 返回 null ⟹ 源名走「收盘价 · Nasdaq · <数据日期>」，绝不再出现「实时 · Nasdaq」。
    /**
     * 美股**当日实时报价**（同域 `/info` 的 `primaryData`）。
     * @param price 交易价（去 $/千分位）；netChg/pct 相对上一交易日收盘；at 取到时刻（本机毫秒，判复用是否过期）；
     *   tradeTs 成交时刻原文；tradeDay 成交日 MM/dd（降级文案用）；realtime = isRealTime 且成交日是美东今天/昨天。
     */
    data class LiveQuote(
        val price: Double, val netChg: Double, val pct: Double,
        val at: Long, val tradeTs: String, val tradeDay: String, val realtime: Boolean,
        /**
         * 成交日闸与 realtime **解耦**：realtime = isRealTime && dayOk（判「这价是不是正在成交」）；
         * 价与涨跌按 dayOk（最近交易日）取 —— 收盘后 isRealTime=false，但那一笔收盘价仍是最近交易日的，照样该用。
         */
        val dayOk: Boolean = false,
        /** 报价来自哪一路：正常 Nasdaq /info，异常时 Eastmoney push2 兜底；文案照实印，不冒充 Nasdaq。 */
        val source: String = "Nasdaq"
    ) {
        /**
         * 从 lastTradeTimestamp 解析**成交日**（美东），供 [olderThanBatch] 判断报价是否早于本批日线。
         * @return 美东当天的毫秒时间戳；解析失败返回 0（调用方按「无法判断」处理，不拒收）。
         */
        fun tradeDateMs(): Long {
            val src = tradeTs.trim()
            if (src.isEmpty()) return 0L
            val m = Regex("^([A-Za-z]{3})\\s+(\\d{1,2}),\\s+(\\d{4})").find(src) ?: return 0L
            val f = java.text.SimpleDateFormat("MMM d, yyyy", Locale.US)
            f.timeZone = java.util.TimeZone.getTimeZone("GMT-4")   // 美东（与 /info 的 ET 同口径）
            f.isLenient = false
            return try {
                f.parse(m.value)?.time ?: 0L
            } catch (_: Exception) {
                0L
            }
        }


        /**
         * 报价是否**早于历史批次的最新交易日**（[batchT] = LastDaily.t）：batchT<=0 或成交日不可解析 ⟹ false（不拒收）；
         * 只有「解析出的日期 < batchT」才判早 ⟹ 收盘后滞后一天的旧报价会被拒。
         * ⚠ 精度是「天」：报价按美东 0 点解析、batchT 按 UTC 0 点，同一天永不判早。
         */
        fun olderThanBatch(batchT: Long): Boolean {
            val td = tradeDateMs()
            return batchT > 0L && td > 0L && td < batchT
        }

        /**
         * 报价本身是否还新鲜：一个刷新周期（[PULL_CYCLE_MS] = 10 分钟）内可复用。
         * ⚠ 必须与 MktCache 的 TTL 取齐：错开会出现「K 线命中缓存、报价已过期」的窗口，屏上从「实时」退回「收盘价」。
         */
        fun fresh(now: Long = System.currentTimeMillis()): Boolean = now - at <= PULL_CYCLE_MS
    }

    /**
     * 实时报价表（品种 → 报价），访问序 LRU + 容量 40：裸 ConcurrentHashMap 只增不减，自选页每轮都会写。
     * 容量与 MktCache(40)、MktSave.MAX(40) 取齐，三个缓存同一量级。
     */
    private val LIVE = object : LinkedHashMap<String, LiveQuote>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LiveQuote>): Boolean =
            size > LIVE_MAX
    }
    private const val LIVE_MAX = 40

    private val liveLock = Any()

    /** 当前品种的实时报价；没有 / 已过期 / 品种不符一律 null（调用方据此降级成「收盘价」）。 */
    fun liveQuoteOf(sym: String): LiveQuote? = synchronized(liveLock) {
        LIVE[sym.trim().uppercase(Locale.US)]
    }?.takeIf { it.fresh() }

    /**
     * 当前品种可用的报价：① 内存里有新鲜期内的 ⟹ 原样返回；② 否则读 [LiveStore] 的落盘值（那是**上一次已知成交**，不是现在的价）⟹ 超新鲜期一律 realtime=false，
     *   源名只印「Nasdaq · <成交日> 收盘」，绝不冒充实时，价格/涨跌仍可用；③ 都没有 ⟹ null（调用方回落日线批次）。
     * ⚠ 调用方仍须过 [liveQuoteForBatch] / [LiveQuote.olderThanBatch]：落盘值可能比刚取到的日线批次还旧。
     */
    fun quoteForDisplay(sym: String): LiveQuote? {
        val su = sym.trim().uppercase(Locale.US)
        if (su.isEmpty()) return null
        liveQuoteOf(su)?.let { return it }
        val saved = LiveStore.load(su) ?: return null
        return if (saved.fresh()) saved else saved.copy(realtime = false)
    }

    /**
     * 「这份报价能不能顶替本批末根收盘」的**唯一判据**（纯函数，零 I/O）：dayOk（最近交易日）、olderThanBatch（不早于本批）、price>0 且有限。
     * 任一条不满足就返回 null，调用方回落本批末根收盘（原行为）。
     */
    fun quoteForPrice(q: LiveQuote?, batchT: Long): LiveQuote? =
        q?.takeIf { it.dayOk && it.price > 0.0 && it.price.isFinite() && !it.olderThanBatch(batchT) }

    /**
     * 现价（**唯一口径**）：盘中（有合格报价）用成交价；收盘/拿不到/报价不合格用本批末根收盘。
     * ⚠ 行情页与自选页都必须走这里 ⟹ 两页现价同数，破位判定不会选出不同的支撑线。纯函数（零 I/O）：取用资格由 [quoteForPrice] 判。
     */
    internal fun currentPriceOf(q: LiveQuote?, lastClose: Double): Double =
        q?.takeIf { it.dayOk && it.price > 0.0 && it.price.isFinite() }?.price ?: lastClose

    /**
     * 「收盘价」的**唯一口径**（纯函数）：有当日日线收盘（[lastDailyOf].close）用它（与涨跌同源）；没有则用本批末根收盘。
     * ⚠ 行情页与自选页都必须走这里 ⟹ 两页收盘价同数。
     */
    internal fun currentCloseOf(dailyClose: Double?, ownLastClose: Double): Double =
        dailyClose?.takeIf { it > 0.0 } ?: ownLastClose

    /**
     * 「新报价能不能盖住旧的」的**唯一判据**（纯函数）：内存（[livePut]）与落盘（[LiveStore.save]）必须同一条规则，否则会出现「内存拒收、盘却被覆盖」的裂口。
     * 同刻（>=）接受：同一轮里两个调用方可能拿到同一份报价。
     */
    internal fun shouldReplace(prevAt: Long, newAt: Long): Boolean = newAt >= prevAt

    private fun livePut(sym: String, q: LiveQuote) {
        val su = sym.trim().uppercase(Locale.US)
        synchronized(liveLock) {
            // 只让**更新**的那一份盖住旧的：自选页定时刷新与行情页可能同时要同一个品种。
            val prev = LIVE[su]
            if (prev == null || shouldReplace(prev.at, q.at)) LIVE[su] = q
        }
        // ⚠ 写盘无条件调，at 闸在 [LiveStore.save] 里面：一处判据、两处落地，不在调用方重复写一遍比较。
        LiveStore.save(su, q)
    }

    /**
     * 报价的**跨进程**留底。与 [MktSave] 同介质、同上限量级（40 个品种）。
     * 只存 /info 已取到的那一份报价本身：不存 K 线、不发请求、不做推导。键 = 大写品种代码；值 = 一条 JSON（价/涨跌/取到时刻/成交时刻/成交日/两个闸）。
     * 读写全程 try/catch —— 留底失败绝不能影响取数。
     */
    object LiveStore {
        private const val SP = "gridcalc_live_v1"
        private const val MAX = 40
        private val lock = Any()
        private var app: Context? = null

        fun attach(c: Context) {
            if (app == null) app = c.applicationContext
            // ⚠ 首次 getSharedPreferences 会同步解析整份 XML（最多 40 条），而 [load] 在 UI 线程调 ⟹ 先在后台预热，把第一次磁盘读挪出首帧（不涉及网络）。
            try { Thread({ prefs() }, "live-store-warm").start() } catch (_: Throwable) {}
        }

        private fun prefs(): android.content.SharedPreferences? =
            app?.getSharedPreferences(SP, Context.MODE_PRIVATE)

        fun save(sym: String, q: LiveQuote) {
            val p = prefs() ?: return
            if (!(q.price > 0.0) || !q.price.isFinite()) return
            try {
                synchronized(lock) {
                    // ⚠ 落盘也要过同一道 at 闸：写盘若在闸外，一条更旧的报价会把盘上更新的那份盖掉 ⟹ 重启后读到的正是被内存否决过的价。
                    val prevAt = p.getString(sym, null)?.let { s ->
                        runCatching { JSONObject(s).optLong("at", 0L) }.getOrDefault(0L)
                    } ?: 0L
                    if (!MktData.shouldReplace(prevAt, q.at)) return
                    val o = JSONObject().apply {
                        put("p", q.price)
                        put("nc", q.netChg)
                        put("pc", q.pct)
                        put("at", q.at)
                        put("ts", q.tradeTs)
                        put("d", q.tradeDay)
                        put("rt", q.realtime)
                        put("ok", q.dayOk)
                        put("src", q.source)
                    }
                    val ed = p.edit().putString(sym, o.toString())
                    // 超上限按「取到时刻」最旧的丢（不是按写入顺序：同一次刷新里 28 个品种几乎同刻）。
                    val all = p.all
                    if (all.size >= MAX) {
                        val drop = all.entries
                            .filter { it.key != sym && it.value is String }
                            .sortedBy { e ->
                                runCatching { JSONObject(e.value as String).optLong("at", 0L) }
                                    .getOrDefault(0L)
                            }
                            .take(all.size - MAX + 1)
                        for (e in drop) ed.remove(e.key)
                    }
                // ⚠ 后台线程用 commit()：apply() 是异步落盘，「写完立刻被杀」正是要修的场景，不能赌落盘时机（~1-3ms，不在 UI 线程）。
                    ed.commit()
                }
            } catch (_: Exception) {
            }
        }

        /** 彻底丢弃某品种的落盘报价（只在「报价被判早于本批日线」时调，见 [MktData.dropLiveQuote]）。 */
        fun remove(sym: String) {
            val p = prefs() ?: return
            try { synchronized(lock) { p.edit().remove(sym).commit() } } catch (_: Exception) {}
        }

        fun load(sym: String): LiveQuote? {
            val s = prefs()?.getString(sym, null) ?: return null
            return try {
                val o = JSONObject(s)
                val price = o.optDouble("p", 0.0)
                if (!(price > 0.0) || !price.isFinite()) null else LiveQuote(
                    price = price,
                    netChg = o.optDouble("nc", 0.0),
                    pct = o.optDouble("pc", 0.0),
                    at = o.optLong("at", 0L),
                    tradeTs = o.optString("ts", ""),
                    tradeDay = o.optString("d", ""),
                    realtime = o.optBoolean("rt", false),
                    dayOk = o.optBoolean("ok", false),
                    source = o.optString("src", "Nasdaq")
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * [LastDaily] = 历史批次实际覆盖到的最新一个日线交易日（`fetchNasdaq` 拿到 daily 后按 t 排序取末根，prevClose 是它前一根收盘）。
     * 屏上价格/涨跌/源名日期必须与「图/支撑所用的那一批历史」同天，不能拿滞后一天的 /info 报价盖上去。
     * 写者唯一：fetchNasdaq；键 = 大写品种代码，容量 40；只读 [lastDailyOf]/[liveQuoteForBatch]。
     */
    data class LastDaily(
        val t: Long, val close: Double, val prevClose: Double,
        /** 这个日线批次的取数时刻（写入时的本机毫秒）；与 MktCache 快照时间比较新旧。 */
        val at: Long = 0L
    )

    private val LAST_DAILY = object : LinkedHashMap<String, LastDaily>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LastDaily>): Boolean =
            size > LAST_DAILY_MAX
    }
    private const val LAST_DAILY_MAX = 40
    private val lastDailyLock = Any()

    fun lastDailyOf(sym: String): LastDaily? =
        synchronized(lastDailyLock) { LAST_DAILY[sym.trim().uppercase(Locale.US)] }

    internal fun putLastDaily(
        sym: String, t: Long, close: Double, prevClose: Double,
        at: Long = System.currentTimeMillis()
    ) {
        if (t <= 0L || !(close > 0.0)) return
        synchronized(lastDailyLock) {
            LAST_DAILY[sym.trim().uppercase(Locale.US)] =
                LastDaily(t, close, prevClose, if (at > 0L) at else System.currentTimeMillis())
        }
    }

    /**
     * A/H 日线批次末根的 t（写者唯一：fetchTencent 的 D 批次）。
     * 只给源名行印「数据日期」用；不进 [LAST_DAILY]——那是美股现价/涨跌口径，混用会改 A/H 现价。
     */
    /** 末根日线 t + 该批次的取数时刻：源名行要么说「收盘日期」，要么说「N 分钟前」（腾讯日线含当日盘中桶）。 */
    data class CnDaily(val t: Long, val at: Long)

    private val CN_DAILY = object : LinkedHashMap<String, CnDaily>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CnDaily>): Boolean =
            size > LAST_DAILY_MAX
    }
    private val cnDailyLock = Any()

    fun cnDailyOf(sym: String): CnDaily? =
        synchronized(cnDailyLock) { CN_DAILY[sym.trim().uppercase(Locale.US)] }

    /**
     * A/H 源名标签（纯函数）：末根日线是今天且正在交易 ⟹ 说取数时刻（腾讯日线含当日盘中桶）；
     * 是今天但已停 ⟹ 日期+盘中；不是今天 ⟹ 日期+收盘；日期未知 ⟹ K线。
     */
    fun cnSourceLabel(dailyT: Long, now: Long, phase: String, ago: String): String {
        if (dailyT <= 0L) return "Tencent · K线"
        val f = java.text.SimpleDateFormat("MM/dd", Locale.US)
        f.timeZone = java.util.TimeZone.getTimeZone("GMT+8")
        val d = f.format(java.util.Date(dailyT))
        return when {
            d != f.format(java.util.Date(now)) -> "Tencent · $d 收盘"
            phase == "开盘" -> "Tencent · $ago"
            else -> "Tencent · $d 盘中"
        }
    }

    internal fun putCnDailyT(sym: String, t: Long, at: Long = System.currentTimeMillis()) {
        if (t <= 0L) return
        synchronized(cnDailyLock) {
            CN_DAILY[sym.trim().uppercase(Locale.US)] = CnDaily(t, if (at > 0L) at else System.currentTimeMillis())
        }
    }

    /**
     * 缓存 vs 最新日线批次的新鲜度判据（纯函数）：缓存命中时若 `LastDaily.at > cacheAt`，说明已有一份比该缓存更新的日线批次 ⟹ 先渲染缓存、再后台刷新一次；否则零 K 线请求。
     * @return true = 需要后台刷新一次；`cacheAt<=0` 或 `lastDailyAt<=0` 时 false。
     */
    fun cacheOlderThanDaily(lastDailyAt: Long, cacheAt: Long): Boolean =
        lastDailyAt > 0L && cacheAt > 0L && lastDailyAt > cacheAt

    /**
     * 为屏上价格/涨跌/日期选一份**不早于历史批次**的报价：没有 LastDaily ⟹ 返回 q；q==null ⟹ null；有 LastDaily 且 q 的成交日更早 ⟹ null（调用方改用 LastDaily 的 close/prevClose/日期）。
     */
    fun liveQuoteForBatch(sym: String, q: LiveQuote?): LiveQuote? {
        if (q == null) return null
        val batchT = lastDailyOf(sym)?.t ?: 0L
        return if (q.olderThanBatch(batchT)) null else q
    }

    /**
     * 这份报价要跟哪一批图配对（毫秒，UTC 零点）= max(内存 [LastDaily] 的最新日, 这一批图最后一根的日期)。
     * ⚠ 为什么要有第二项：冷启动时 LAST_DAILY 为空，落盘的旧报价会被拿去配另一天的批次，算出「旧价对新支撑」的距离，而屏上没有任何东西交代这个价是哪天的。
     */
    fun batchAnchor(sym: String, lastBarT: Long): Long {
        val d = lastDailyOf(sym)?.t ?: 0L
        return if (d > lastBarT) d else lastBarT
    }

    // ⛔ 已退役：行情页的「独立实时价刷新口」。报价只有一个来源——统一拉取那一轮（自选定时刷新 wantLive=true，或行情页自己的 K 线腿），
    //   写进同一份缓存（内存 LIVE / 落盘 LiveStore），行情页与自选页都从那里读；不要在这里再加「按需补拉」的出口：请求量会重新变成 N 个入口各自为政。

    /** 清掉某品种的实时报价标记。每次取数开始/失败都要调，否则上一轮的「实时」会贴到这一轮（这一轮可能压根没取到价）。 */
    fun clearLiveQuote(sym: String) {
        synchronized(liveLock) { LIVE.remove(sym.trim().uppercase(Locale.US)) }
    }

    /**
     * 报价被判**早于本批日线**时的彻底丢弃（内存 + 落盘都清）。
     * ⚠ 与 [clearLiveQuote] 分工：后者只撤屏上的实时标记、落盘那份留着（重启后靠它显示上一次已知成交）；
     *   这里丢的是「已判定不配与本批配对」的报价，留着会被重新捞出来当现价。
     */
    fun dropLiveQuote(sym: String) {
        val su = sym.trim().uppercase(Locale.US)
        clearLiveQuote(su)
        LiveStore.remove(su)
    }

    /**
     * 实时价请求的**独立小预算**（毫秒）：与历史请求并发发，谁也不用等谁。
     * ⚠ 不可改回「吃历史请求的剩余预算」：历史包一慢就只剩几百毫秒，最小的请求反而先被饿死。
     * 值按真机量级定：直连 /info 0.57–0.98s，模拟器 3s 会超时 ⟹ 取 8s；再慢就降级（如实写收盘价+日期）。
     */
    private const val LIVE_INFO_MS = 8000

    /** `10/15/2026` → `10/15`（降级文案里的数据日期，取不到就返回空串，不编）。 */
    private fun mmddOf(tradeTs: String): String {
        val m = Regex("^([A-Za-z]{3}) (\\d{1,2}), (\\d{4})").find(tradeTs.trim()) ?: return ""
        val mon = when (m.groupValues[1].lowercase(Locale.US)) {
            "jan" -> "01"; "feb" -> "02"; "mar" -> "03"; "apr" -> "04"
            "may" -> "05"; "jun" -> "06"; "jul" -> "07"; "aug" -> "08"
            "sep" -> "09"; "oct" -> "10"; "nov" -> "11"; "dec" -> "12"
            else -> return ""
        }
        // ⚠ 必须补零：调用方按 "MM/dd" 生成 today/yest，不补零则每月 1–9 号永远判不成「本交易日」，整份报价被丢弃、价与涨跌退回 K 线末根。
        return mon + "/" + m.groupValues[2].padStart(2, '0')
    }

    /**
     * 同域 /info 取当日实时报价（零新源，host 与 [fetchNasdaq]/[fetchTgt] 相同）。
     * ⚠ isRealTime 单独信不过（收盘后可能仍为 true 而价是上一交易日的）⟹ 加一道成交日闸：成交日必须是美东今天或昨天；
     *   不满足则 realtime=false，屏上走「收盘价 · Nasdaq · <日期>」，不冒充实时。
     * ⚠ [stillCurrent] 是行情页的请求序号闸：防慢的那一轮把快的那一轮的实时价覆盖掉（自选页不带，取到就记）。
     */
    private fun fetchNasdaqInfo(
        sym: String, timeoutMs: Int, stillCurrent: () -> Boolean = { true }
    ): LiveQuote? {
        if (timeoutMs <= 0) return null
        // ⚠ 报价请求走独立 lane：与 /historical 同 host 共用并发闸时，这张 1.2KB 小票会被大包占住许可，
        //   闸等待 + 8s 读超时超过 fetchNasdaq 的 join 预算 ⟹ 报价被丢、屏上回落成前一日收盘。
        // ⚠ 发请求前先查 fresh()：已有未过期报价就不必再打（同一品种可能被多条路径请求）。
        if (liveQuoteOf(sym) != null) return null
        val enc = URLEncoder.encode(sym.trim().uppercase(Locale.US), "UTF-8")
        val j = try {
            JSONObject(get(
                "https://api.nasdaq.com/api/quote/$enc/info?assetclass=stocks",
                accept = "application/json", ua = "Mozilla/5.0", timeoutMs = timeoutMs,
                gateLane = "nasdaq-info"))
        } catch (e: Exception) {
            return fetchEastmoneyInfo(sym, timeoutMs, stillCurrent, e)
        }
        val pd = j.optJSONObject("data")?.optJSONObject("primaryData")
            ?: return fetchEastmoneyInfo(sym, timeoutMs, stillCurrent, null)
        fun num(x: Any?): Double =
            x?.toString()?.replace("$", "")?.replace(",", "")?.replace("%", "")
                ?.toDoubleOrNull() ?: 0.0
        val px = num(pd.opt("lastSalePrice"))
        if (!(px > 0.0)) return fetchEastmoneyInfo(sym, timeoutMs, stillCurrent, null)
        val ts = pd.optString("lastTradeTimestamp", "")
        val tradeDay = mmddOf(ts)
        // 成交日闸：与"美东今天/昨天"逐日比对（`isRealTime` 之外的独立判据）
        val et = java.util.TimeZone.getTimeZone("GMT-4")
        val df = java.text.SimpleDateFormat("MM/dd", Locale.US).apply { timeZone = et }
        val now = System.currentTimeMillis()
        val today = df.format(java.util.Date(now))
        val yest = df.format(java.util.Date(now - 86_400_000L))
        val real = pd.optBoolean("isRealTime", false) &&
            tradeDay.isNotEmpty() && (tradeDay == today || tradeDay == yest)
        if (!stillCurrent()) return null   // 屏上已经不是这一轮了，别把它的价贴上去
        return LiveQuote(
            price = px, netChg = num(pd.opt("netChange")), pct = num(pd.opt("percentageChange")),
            at = now, tradeTs = ts, tradeDay = tradeDay, realtime = real,
            dayOk = tradeDay.isNotEmpty() && (tradeDay == today || tradeDay == yest)
        )
    }

    /** Nasdaq /info 超时的兜底腿：同 host 再重试也常一起挂 ⟹ 用东财 push2 的 US secid（105/106/107，[emSecid] 已在用）。f43/f60/f169 是 ×1000、f86 是秒级成交时刻；[source] 如实标 Eastmoney，绝不冒充 Nasdaq。 */
    private fun fetchEastmoneyInfo(
        sym: String, timeoutMs: Int, stillCurrent: () -> Boolean, cause: Exception? = null
    ): LiveQuote? {
        val sid = emSecid(sym)
        val u = "https://push2.eastmoney.com/api/qt/stock/get?secid=$sid" +
            "&fields=f43,f57,f60,f86,f169&ut=fa5fd1943c7b386f172d6893dbfba10b"
        val j = JSONObject(get(u, timeoutMs = timeoutMs, gateLane = "em-realtime"))
        val d = j.optJSONObject("data") ?: return null
        fun scaled(v: Any?): Double = (v?.toString()?.toDoubleOrNull() ?: 0.0) / 1000.0
        val px = scaled(d.opt("f43"))
        if (!(px > 0.0) || !px.isFinite()) return null
        val prev = scaled(d.opt("f60"))
        val tsSec = d.optLong("f86", 0L)
        val etFmt = java.text.SimpleDateFormat("MMM d, yyyy h:mm a 'ET'", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("GMT-4")
        }
        val tradeTs = if (tsSec > 0L) etFmt.format(java.util.Date(tsSec * 1000L)) else ""
        val tradeDay = mmddOf(tradeTs)
        val now = System.currentTimeMillis()
        val dayFmt = java.text.SimpleDateFormat("MM/dd", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("GMT-4")
        }
        val today = dayFmt.format(java.util.Date(now))
        val yest = dayFmt.format(java.util.Date(now - 86_400_000L))
        val dayOk = tradeDay.isNotEmpty() && (tradeDay == today || tradeDay == yest)
        // 东财 f86 可能比本机时钟快几秒；允许 1 分钟负偏移，否则盘中会误标成「收盘」。
        val freshEnough = tsSec > 0L && now - tsSec * 1000L in -60_000L..15L * 60_000L
        if (!stillCurrent()) return null
        val net = if (prev > 0.0) px - prev else scaled(d.opt("f169"))
        val pct = if (prev > 0.0) net / prev * 100.0 else 0.0
        val src = "Eastmoney"
        android.util.Log.i("MktQuote", "实时价兜底 " + sym.trim().uppercase(Locale.US) +
            " src=" + src + " px=" + px + " ts=" + tradeTs + " day=" + tradeDay +
            (if (cause != null) " cause=" + cause.javaClass.simpleName else ""))
        return LiveQuote(
            price = px, netChg = net, pct = pct,
            at = now, tradeTs = tradeTs, tradeDay = tradeDay,
            realtime = dayOk && freshEnough, dayOk = dayOk, source = src
        )
    }
    /**
     * `Oct 15, 2026 12:22 PM ET` → `12:22 ET`。
     * ⚠「实时」必须带上它是哪一刻的价：命中缓存那一轮不发请求、屏上配的是上一次取数当时的报价，用户读「实时 · Nasdaq」会以为是现在的价。
     * ⟹ 把成交时刻原样印出（数据里就有），取不到就不加这一段，宁可少说。
     */
    fun liveClock(tradeTs: String): String {
        val m = Regex("(\\d{1,2}:\\d{2})\\s*(AM|PM)", RegexOption.IGNORE_CASE)
            .find(tradeTs.trim()) ?: return ""
        return m.groupValues[1] + " " + m.groupValues[2].uppercase(Locale.US) + " ET"
    }

    // 美股唯一腿（stockLegs 的 stock 分支）；fetchTgt 与它同域名同网络层。
    //
    // ① 窗口按周期定（服务端单包封顶 ~1517 行，月/季线给不满是上限不是回退）：
    //   D 620 天 ≈425 根（≥ 阈值要的 401 根）；W 1200 天 165 根；M 3720 天 72 根；Q 9300 天 24 根。
    //   回包带 Cache-Control: no-cache ⟹ 每次都真回源，没有 CDN 可省。
    // ② 超时预算：historical 默认 7s；/info 有独立小预算（8s）且与历史并发 ⟹ 一次切周期最坏 = max(7s,8s)。
    //   网络失败不再换 etf 整包重试（换 assetclass 也照样挂，只把等待翻倍）。
    // ③ 实时价可选：wantLive 默认 false，只有行情页传 true；自选页不传（不显示实时价，且会把 LIVE 覆盖）。
    fun fetchNasdaq(
        sym: String, tf: String, count: Int, timeoutMs: Int = 7000,
        stillCurrent: () -> Boolean = { true },
        wantLive: Boolean = false,
        /** 是否把「最新日线」写进 LastDaily：只有行情页 K 线批次（[acquire] → [fetchStocks]）传 true；辅助调用（如 allTimeHigh）必须 false，否则会刷新 LastDaily.at 让下次缓存命中误判「日线更新」。 */
        recordLastDaily: Boolean = true
    ): List<VendorKs> {
        val n = max(5, min(STEP_BARS, count))
        val symU = sym.trim().uppercase(Locale.US)
        // ⚠ 刻意不清 LIVE：失败态是「保留旧数据 + 明确标注」，那些数在成功之前一直挂着；失败分支另有 clearLiveQuote 清 LIVE，避免「未取到」与「实时」同屏打架。
        // ── 窗口：按周期各给一个「够 100 根显示 + 余量」的天数 ──
        val days = min(NQ_MAX_WINDOW_DAYS, when (tf) {
            "D" -> 620L            // ≈425 根交易日（≥ stepCloses 要的 401 根）
            "W" -> 1200L           // 165 根周线
            "M" -> 3720L           // 72 根月线（= 服务端单包上限 1517 行）
            else -> 9300L          // 季线：24 根（同上，服务端只给得到 6 年日线）
        })
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val from = Calendar.getInstance(utc).apply { add(Calendar.DAY_OF_YEAR, -days.toInt()) }
        val df = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = utc }
        val fromdate = df.format(from.time)
        // ── 实时价（同域 /info）：并发发、独立小预算 ──
        // ⚠ 它只有 ~1.2 KB，绝不该被 165 KB 的历史包挤掉预算；并发不影响数据正确性（调用方在 join 后才读 LIVE）。
        // ⚠ 用 AtomicReference 收口线程内结果，join 后读取。
        val liveRef = java.util.concurrent.atomic.AtomicReference<LiveQuote?>(null)
        val liveTh = if (wantLive) Thread {
            try {
                liveRef.set(fetchNasdaqInfo(sym, LIVE_INFO_MS, stillCurrent))
            } catch (e: Exception) {
                // ⚠ 退化不许完全静默：一条 Log.i（正式 tag MktQuote），用户报「价是死的」时 adb logcat -s MktQuote 能看出是没取到还是没请求。
                android.util.Log.i("MktQuote", "实时价未取到: " + symU + " tf=" + tf +
                    " (" + e.javaClass.simpleName + ": " + e.message + ")")
            }
        }.also { it.start() } else null
        // ⚠ 历史腿抛异常时也必须收口实时腿，否则 /info 已取到价却因 join 块在抛异常之后而永远不写 LIVE；写者只有一个：只有 wantLive 的调用方才写 LIVE。
        fun joinLive() {
            val th = liveTh ?: return
            try {
                th.join(LIVE_INFO_MS.toLong() + 2000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            val q = liveRef.get()
            val batchT = lastDailyOf(symU)?.t ?: 0L
            android.util.Log.i("MktQuote",
                "报价对账 $symU day=${q?.tradeDay} tradeDate=${q?.tradeDateMs()} batchT=$batchT older=${q?.olderThanBatch(batchT)}")
            if (q != null && q.olderThanBatch(batchT)) {
                dropLiveQuote(symU)
                android.util.Log.i("MktQuote",
                    "报价 ${q.tradeDay} 早于历史批次，已丢弃: $symU")
            } else {
                q?.let { livePut(symU, it) }
            }
        }
        // assetclass=stocks 只收正股（SPY/QQQ 等 Arca ETF 会回 code1001 Symbol not exists）：先按 stocks 取、无可用行再按 etf 取同一接口，类别由服务端回包判定、不按代码名单写死。
        var daily: MutableList<KLine>
        try {
            daily = nasdaqDaily(sym, fromdate, "stocks", timeoutMs)
            if (daily.isEmpty()) {
                // ⚠ 只在「**取到了但一行可用行都没有**」时才换 assetclass；真网络失败上面已经抛出。
                daily = nasdaqDaily(sym, fromdate, "etf", timeoutMs)
            }
        } catch (e: Exception) {
            joinLive()
            throw e
        }
        daily.sortBy { it.t }
        // ⚠ 记下「历史批次实际覆盖到的最新日线」：后面的 /info 报价必须不早于它；prevClose = 末根的前一根日线收盘（日涨跌 = close − prevClose）。
        if (recordLastDaily && daily.isNotEmpty()) {
            val last = daily.last()
            val prevClose = if (daily.size >= 2) daily[daily.size - 2].c else 0.0
            putLastDaily(symU, last.t, last.c, prevClose)
            android.util.Log.i("MktQuote",
                "日线批次 $symU t=${last.t} close=${last.c} prev=$prevClose")
        }
        // ⚠ 日线不能过 resampleDaily：它的 else 分支是「按周并桶」，tf="D" 落进去会把日线静默并成周线（阈值要的 401 根日收盘变成周收盘、静默算错）。W/M/Q 才重采样，D 直通。
        val ks = if (tf == "D") daily else resampleDaily(daily, tf)
        // 历史成功路径在这里收口；失败路径在 catch 里已调同一个函数。
        joinLive()
        if (ks.size < 3) throw Exception("行情拉取失败(网络或品种名不对)")
        return listOf(VendorKs("NQ", ks.takeLast(n)))
    }

    // nasdaq historical 单 assetclass 取回日线行。
    // ⚠ 网络异常改为抛出：调用方据此不再整包重试 etf（换 assetclass 也照样挂，只把等待翻倍），直接如实报「各行情源都不可达」；只有「取到了但解析不出可用行」才返回空列表。
    private fun nasdaqDaily(
        sym: String, fromdate: String, assetClass: String, timeoutMs: Int
    ): MutableList<KLine> {
        val out = mutableListOf<KLine>()
        val enc = URLEncoder.encode(sym.trim().uppercase(Locale.US), "UTF-8")
        // ⚠ 请求带上唯一 query 强制回源：10 年窗口的 CDN 缓存会少最新一根（2513 vs 2514 行）。
        val j = JSONObject(get(
            "https://api.nasdaq.com/api/quote/$enc/historical?assetclass=$assetClass&fromdate=$fromdate&limit=9999&_=${System.currentTimeMillis()}",
            accept = "application/json", ua = "Mozilla/5.0", timeoutMs = timeoutMs))
        try {
            val rows = j.optJSONObject("data")?.optJSONObject("tradesTable")?.optJSONArray("rows")
                ?: JSONArray()
            fun num(x: Any?): Double {
                val v = x?.toString()?.replace("$", "")?.replace(",", "")?.toDoubleOrNull()
                return v ?: 0.0
            }
            for (i in 0 until rows.length()) {
                val r = rows.optJSONObject(i) ?: continue
                val t = parseNasdaqDate(r.optString("date", ""))
                val h = num(r.opt("high"))
                if (t == 0L || !(h > 0)) continue
                out.add(KLine(t, num(r.opt("open")), h, num(r.opt("low")),
                    num(r.opt("close")), num(r.opt("volume")), 0.0))
            }
        } catch (_: Exception) {
 // 解析失败按「没有可用行」处理（会走 etf 那一次重试）
        }
        return out
    }

    /**
     * 韩股腿：Naver，是韩股的**唯一腿**（stockLegs 的 kr 分支只有本函数）——取不到即如实无源、不换源拼数，请求成本恒为 1 次。
     * 可达性：api.finance.naver.com 从中国大陆出口 HTTP 200、免 Referer，日/周/月都有且有成交量。
     *
     * 【三个坑，改这里的人必读】
     *   ① 返回不是合法 JSON（单引号 + 韩文表头 + 缩进）⟹ JSONObject 会抛异常，只能正则/逐行解析。
     *   ② 列序是标准 OHLC（开,高,低,收），**与东财相反**：o=p[2], h=p[3], l=p[4], c=p[5]；照东财抄会把高低收整组错位。
     *   ③ 日期是 `yyyyMMdd` ⟹ 既有 parseNasdaqDate 认不出（返回 0 ⟹ 整批被丢），本函数另用 SimpleDateFormat("yyyyMMdd")。
     *
     * 【周期映射】day/week/month → D/W/M；Q 传 timeframe=month，由调用方 prep 的 toQuarterly 三月合成（与东财同一条既有路径，不新增第二套合成）；周/月是源原生聚合值。
     *
     * 【收盘价口径差】Naver 取当天最后一笔盘后价（20:34 KST，与 KRX 收盘竞价差 0.1%~0.9%），成交量口径也差约 2%——是口径差不是 bug。
     *
     * 【失败即「这条腿没有」】解析不到 ≥3 根 ⟹ emptyList()，由 raceOk 判 noData 并记 20s 软熔断，本函数不自己造文案。
     */
    fun fetchNaver(sym: String, tf: String, count: Int, timeoutMs: Int = 8000): List<VendorKs> {
        val code = sym.trim().uppercase(Locale.US)
        // 只接韩股（6 位数字）。别的市场有自己的腿链，别让这条腿被误投。
        if (!Regex("^\\d{6}$").matches(code)) return emptyList()
        val n = max(5, min(STEP_BARS, count))
        // 周期 → Naver 的 timeframe（Q 用月线，合成交给调用方 prep 的 toQuarterly）
        val period = when (tf) {
            "W" -> "week"
            "M", "Q" -> "month"
            else -> "day"
        }
        // 取数窗口：Naver 只收 startTime/endTime（无根数参数）⟹ 按周期反推日历天数再 takeLast(n)；系数是反推不是精确值（1 根日线≈2.5 日历日、周线≈9 日、月线≈35），宁可多取。
        val perBarDays = when (period) {
            "week" -> 9
            "month" -> 35
            else -> 3
        }
        val sdf = java.text.SimpleDateFormat("yyyyMMdd", Locale.US)
        sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
        val now = System.currentTimeMillis()
        val endTime = sdf.format(java.util.Date(now))
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        cal.timeInMillis = now
        cal.add(java.util.Calendar.DAY_OF_YEAR, -perBarDays * n)
        val startTime = sdf.format(cal.time)
        val u = "https://api.finance.naver.com/siseJson.naver?symbol=" + code +
            "&requestType=1&startTime=" + startTime + "&endTime=" + endTime +
            "&timeframe=" + period
        // ⚠ 用 uaRnd()（既有实现）而不是写死 UA：与其它腿同一套反限流约定。
        val s = get(u, null, uaRnd(), timeoutMs)
        // 正则逐行取值。列序见上方坑②：日期, 开, 高, 低, 收, 量（**标准 OHLC**）。
        val re = Regex(
            "\\[\\s*\"(\\d{8})\"\\s*,\\s*([-0-9.]+)\\s*,\\s*([-0-9.]+)\\s*," +
                "\\s*([-0-9.]+)\\s*,\\s*([-0-9.]+)\\s*,\\s*([-0-9.]+)"
        )
        val out = mutableListOf<KLine>()
        for (m in re.findAll(s)) {
            val t = parseNaverDate(m.groupValues[1])
            val o = m.groupValues[2].toDoubleOrNull() ?: 0.0
            val h = m.groupValues[3].toDoubleOrNull() ?: 0.0
            val l = m.groupValues[4].toDoubleOrNull() ?: 0.0
            val c = m.groupValues[5].toDoubleOrNull() ?: 0.0
            val v = m.groupValues[6].toDoubleOrNull() ?: 0.0
            if (t == 0L || !(h > 0)) continue
            out.add(KLine(t, o, h, l, c, v, 0.0))
        }
        if (out.size < 3) return emptyList()
        out.sortBy { it.t }
        val ks = out.takeLast(n)
        return listOf(VendorKs("NV", ks))
    }

    /** Naver 日期是 `yyyyMMdd`，既有 [parseNasdaqDate] 不认；本解析与它同一套约定：UTC、isLenient=false、失败返回 0 不抛。 */
    private fun parseNaverDate(s: String): Long {
        return try {
            val f = java.text.SimpleDateFormat("yyyyMMdd", Locale.US)
            f.timeZone = java.util.TimeZone.getTimeZone("UTC")
            f.isLenient = false
            f.parse(s.trim())?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    // 东财 K 线超时(ms)。勿再下调：东财常 >6s，调低会让每腿被砍、整链落到 Nasdaq 且源行一直显示纳斯达克。
    const val EM_TIMEOUT_MS = 10000

    // 空数据 ≠ 网络失败：用类型区分而不是文案（文案会被调用方改写、不可靠）。
    internal class EmNoDataException(msg: String) : Exception(msg)

    // 东财只服务大宗/金银与步长阈值；股票各有单源（美股 Nasdaq、韩股 Naver、A/港股腾讯），用户要求「不切源」：
    // 混源会让用户以为看的是同一条数据、实际口径已变。失败文案两类不混：抛异常→「东方财富不可达」；返回空→「东方财富没有该品种数据」。
    // ---------- 反限流：随机 UA + 失败源短时记忆 ----------
    // 随机UA(开源项目通用做法):固定 UA 容易被识别成爬虫。
    private val UAS = arrayOf(
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36 Edg/122.0.0.0",
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.3 Safari/605.1.15",
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_3 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.3 Mobile/15E148 Safari/604.1"
    )
    fun uaRnd(): String = UAS[(Math.random() * UAS.size).toInt()]

    // 东财 push2his 有反爬：猛打会把临时故障拖成长时间故障
    private val SRCBAD = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val SRCBAD_MS = 10 * 60 * 1000L

    /**
     * 熔断键 = 「源 × 市场」（如 `东财|kr`）：三链共用源名，键不细会跨链连坐（黄金东财超时 → 韩股东财腿被熔断 10 分钟）。
     * 只把键变细，表仍是 SRCBAD/SRCBAD_SOFT 两张；UI 侧腿名必须过 [vendorName] 剥掉 `|市场` 再上屏。
     * ⚠ 与 [HttpGate] 的键刻意不同：闸按 host（限流是出口 IP 级），熔断按源×市场（连坐是 bug），别合并。
     */
    private fun srcKey(vendor: String, market: String): String =
        vendor + "|" + (if (market.isEmpty()) "stock" else market)

    /**
     * 空响应短熔断（SRCBAD_SOFT，20s）：限流返回的是空不是异常，只记 SRCBAD 的话「—无源」永不恢复。
     * 冷却 20s 是因为限流几十秒就恢复；SRCBAD 的 10 分钟是给「网络不可达」的，共用一张表只能二选一，会把源长时间钉死。
     * ⚠ srcBadSkip 只认 SRCBAD；softSrcSkip 只在 fetchStocks / fetchMetals / stepCloses 的 filter 处读；
     *   fetchTgt/FX/MktSuggest/fetchCryptoLeg 不走 raceOk、不进这两张表（出网闸 HttpGate 在 get() 出口，全仓唯一，无旁路）。
     */
    private val SRCBAD_SOFT = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val SRCBAD_SOFT_MS = 20 * 1000L

    /**
     * 源名 → host 路由：无状态、非第二张熔断表；唯一用途是把空响应事件落到 host 上喂给 [HttpGate] 冷却。源删除时映射随删。
     */
    private val SRC_HOST = mapOf(
        "东财" to "push2his.eastmoney.com",
        "Nasdaq" to "api.nasdaq.com",
        // 单源腿必须在这里有 host：漏了 srcSoftMark 拿不到 host、闸冷却静默失效。
        "Naver" to "api.finance.naver.com",
        // A/港股唯一腿（fetchTencent）：漏了它，腾讯空响应永远不会让闸冷却。
        "Tencent" to "web.ifzq.gtimg.cn"
    )

    private fun srcSoftMark(name: String) {
        SRCBAD_SOFT[name] = System.currentTimeMillis()
        // 空响应这条事件同时喂闸的冷却：状态仍只存 SRCBAD_SOFT 一张表，闸把同一事件落到 host 上、把发车时刻往后推。
        SRC_HOST[name.substringBefore('|')]?.let { HttpGate.cool(it) }
    }

    /** 该腿当前还剩多久冷却（硬 10min / 软 20s 取较大者），0 = 无冷却；只读既有两表，供源状态行的「冷却中 N 秒」文案。 */
    private fun srcCoolLeftMs(name: String): Long {
        val now = System.currentTimeMillis()
        val hard = SRCBAD[name]?.let { (SRCBAD_MS - (now - it)).coerceAtLeast(0L) } ?: 0L
        val soft = SRCBAD_SOFT[name]?.let { (SRCBAD_SOFT_MS - (now - it)).coerceAtLeast(0L) } ?: 0L
        return max(hard, soft)
    }
    /** 限流软熔断：冷却 20s 内跳过这一条腿。与 [srcBadSkip] 的 10 分钟硬熔断并存。 */
    private fun softSrcSkip(name: String): Boolean {
        val t = SRCBAD_SOFT[name] ?: return false
        return System.currentTimeMillis() - t < SRCBAD_SOFT_MS
    }

    fun srcBadMark(name: String) { SRCBAD[name] = System.currentTimeMillis() }
    fun srcBadSkip(name: String): Boolean {
        val t = SRCBAD[name] ?: return false
        return System.currentTimeMillis() - t < SRCBAD_MS
    }
    /** 取某源最近一次失败的时刻，用于源状态行算「冷却中 N 分 M 秒」。 */
    fun srcBadAt(name: String): Long? = SRCBAD[name]

    /** 逐腿状态，只给 UI 看；只加字段透传，不改取数行为。 */
    class LegInfo(
        val name: String,
        val hit: Boolean,      // 本次竞速命中
        val failed: Boolean,   // 投了但失败(网络/限流)
        val skipped: Boolean   // 没投:熔断 / 软冷却 / 前腿命中即停 / 预算耗尽(handoff 要求可见)
    ) {
    }

    /** 竞速结果:赢家 + 各腿的失败性质(抛异常=网络/限流;返回空=源正常但没这个品种) + 逐腿明细 */
    private class Race(
        val win: VendorKs?,
        val anyNoData: Boolean,
        val legs: List<LegInfo> = emptyList()
    )

    /**
     * 每个品种最近一次竞速的逐腿结果，供源状态行渲染；只透传 SRCBAD/raceOk 已算出的东西，不新增取数逻辑。
     * ⚠ 必须按品种记账：缓存命中路径不发请求、不发布新腿，全局一批会串显示（TSLA 显示 Naver 那类回归）。
     *   读取一律走 [legsOf]/[legsAtOf]，本进程没为该品种发过布 ⟹ 空 ⟹ 显示「未取到」，绝不显示别人的腿；也不留全局「最新一批」出口。
     */
    /** 一批腿的载体：腿 + 产生时刻（`at` 是**值实际产生**的时刻，非当前时刻）。 */
    private class LegBatch(val legs: List<LegInfo>, val at: Long)

    /** 按品种存的腿批次；取数线程写、UI 线程读 ⟹ 必须是并发容器。 */
    private const val LEGS_MAX = 256
    private val legsBySym =
        java.util.concurrent.ConcurrentHashMap<String, LegBatch>()

    private fun trimLegs() {
        while (legsBySym.size > LEGS_MAX) {
            val oldest = legsBySym.entries.minByOrNull { it.value.at }?.key ?: return
            legsBySym.remove(oldest)
        }
    }

    /** 行情符号唯一规范化入口；不规范化的话搜索、缓存、腿账本和 secid 会把它当成另一只美股。 */
    fun canonicalSym(s: String): String {
        val u = s.trim().uppercase(Locale.US)
        // 天然气入口只收这四个已知别名；不要把任意 NG 前缀误判成同一商品。
        return when (u) {
            "NATGAS", "NG", "NG=F", "NG00Y" -> "NG00Y"
            else -> u
        }
    }

    /** 历史留底/偏好键中可能出现的天然气别名（新写入一律用 NG00Y）。 */
    internal val NATGAS_ALIASES = arrayOf("NATGAS", "NG", "NG=F")
    private val GAS_LEGACY = NATGAS_ALIASES

    /** 品种规范化：与 mkLoad 写 lastSym 的口径一致（trim + 大写），两侧都过它才可比。 */
    private fun normSym(s: String): String = canonicalSym(s)

    /**
     * 屏幕品种 → 实际投出去的取数键（gold→`GC=F`、silver→`SI=F`，其余 = 规范化原码）。
     * 腿账本挂在取数键名下，查询时屏幕名与取数键任一命中即算本品种（[batchOf]），只按屏幕名查会让黄金源名行显示「未取到」。
     * ⚠ 唯一定义处：MktPanel.mkLoad 的 ysym 也调它，两处各写一份 when 必然漂移。
     */
    fun fetchKeyOf(sym: String): String {
        val u = normSym(sym)
        return when (symType(u)) {
            "gold" -> "GC=F"
            "silver" -> "SI=F"
            else -> u
        }
    }

    /** 该品种批次的读取：先试规范化屏幕名，再试取数键（贵金属别名，见 [fetchKeyOf]）。 */
    private fun batchOf(sym: String): LegBatch? {
        val u = normSym(sym)
        return legsBySym[u] ?: legsBySym[fetchKeyOf(sym)]
    }

    /** 读指定品种最近一次竞速的腿；本进程没发过布 → emptyList()（调用方显示「未取到」，绝不显示上一个品种的腿）。 */
    fun legsOf(sym: String): List<LegInfo> = batchOf(sym)?.legs ?: emptyList()

    /**
     * 把「缓存/留底命中的这一批」记进腿账本（hit=false：本轮确实没发请求）。
     * 必须有它：命中缓存不走 [publishLegs]，账上没有这批源名行就显示「未取到」——数据明明在屏上。
     * @param atMillis 这批数据产生时刻；0 = 本次刚生成，负数 = 留底无可核验时间。
     */
    fun publishCachedLegs(sym: String, vs: List<VendorKs>, atMillis: Long = 0L) {
        val u = normSym(sym)
        if (u.isEmpty() || vs.isEmpty()) return
        val rows = vs.map { LegInfo(vendorName(it.v), hit = false, failed = false, skipped = false) }
        val producedAt = when {
            atMillis > 0L -> atMillis
            atMillis < 0L -> 0L // 留底时间未知：不伪装成刚刚生成
            else -> System.currentTimeMillis()
        }
        legsBySym[u] = LegBatch(rows, producedAt)
        trimLegs()
    }

    /** 同 [legsOf]：本品种没有批次 → 0L（读取侧据此不报别人的产生时刻）。 */
    fun legsAtOf(sym: String): Long = batchOf(sym)?.at ?: 0L



    /**
     * 竞速进行中：腿账本存的是「上一次已完成」的结果，没有它取数中途会把上一次失败误报成「刚刚全挂了」。
     * 复位必须在 finally —— 异常路径也必须复位。
     */
    @Volatile var fetching: Boolean = false
        private set

    /**
     * 顺序替补（用户裁定取消竞速）：按 pool 顺序依次试，第一条 prep 成功的腿即胜出，后面根本不发请求（标 skipped）。
     * 竞速的前提「各腿数据等价」不成立：有的腿成交量全 0、先到不等于更好，且结果不确定（第一次有第二次没了）。
     * 返回类型 Race 与 LegInfo 语义不变，三处调用点一行不改；硬/软熔断标记照打；waitMs 仍是总预算，超了就收场。
     */
private fun raceOk(
        pool: List<Pair<String, () -> List<VendorKs>>>,
        prep: (VendorKs?) -> VendorKs?,
        waitMs: Long
    ): Race {
        if (pool.isEmpty()) return Race(null, false)
        val info = java.util.concurrent.ConcurrentHashMap<String, LegInfo>()
        for ((nm, _) in pool) info[nm] = LegInfo(nm, hit = false, failed = false, skipped = false)
        val deadline = System.currentTimeMillis() + waitMs
        var noData = false
        var winner: VendorKs? = null
        val tried = mutableListOf<String>()
        for ((nm, fn) in pool) {
            if (System.currentTimeMillis() >= deadline && tried.isNotEmpty()) {
                // 总预算耗尽：剩下的腿没试，如实标 skipped，不假装它们失败
                info[nm] = LegInfo(nm, hit = false, failed = false, skipped = true)
                continue
            }
            tried.add(nm)
            var v: VendorKs? = null
            var threw = false
            try { v = prep(fn().firstOrNull()) } catch (_: Exception) { srcBadMark(nm); threw = true }
            // ⚠ 空响应也软熔断（限流）。抛异常走 10 分钟硬熔断；空响应只走 20s 软熔断。
            if (v == null && !threw) srcSoftMark(nm)
            if (!threw && v == null) noData = true
            if (v != null) {
                info[nm] = LegInfo(nm, hit = true, failed = false, skipped = false)
                winner = v
                break   // ← 替补模式：**赢面即止**，后面的腿不发请求
            }
            info[nm] = LegInfo(nm, hit = false, failed = threw, skipped = false)
        }
        // 胜出之后没轮到的那几条，如实标 skipped
        val hitAny = winner != null
        for ((nm, _) in pool) {
            val cur = info[nm] ?: continue
            if (cur.skipped || cur.hit || cur.failed) continue
            if (!hitAny && tried.contains(nm)) continue   // 试过但没成，failed 已在上面记
            info[nm] = LegInfo(nm, hit = false, failed = false, skipped = true)
        }
        return Race(winner, noData, info.values.toList())
    }

    /**
     * 失败文案第三类「有腿压根没投」：判据 legs.size > pool.size（被硬/软熔断滤掉时前两类都不成立，先判这类）。
     * pool == legs（全熔断回退全试）时不报——那几腿真投了，结果由前两类表达。
     * 文案刻意不含「都没有该品种数据」「都不可达」子串：MktPanel.t210FailText 按 contains 分档，含了会被翻成错的那句。
     */
    private fun allDeadText(
        legs: List<Pair<String, () -> List<VendorKs>>>,
        pool: List<Pair<String, () -> List<VendorKs>>>,
        anyNoData: Boolean
    ): String {
        val tried = pool.map { it.first }.toSet()
        val notTried = legs.map { it.first }.filter { it !in tried }
        if (notTried.isNotEmpty()) {
            val left = notTried.maxOf { srcCoolLeftMs(it) } / 1000
            val names = notTried.joinToString("、") { vendorName(it) }
            return "限流冷却中，已跳过（" + names +
                (if (left > 0) "，约 ${left}s 后恢复" else "") + "），当前无兜底源"
        }
        return if (anyNoData) "各行情源都没有该品种数据" else "各行情源都不可达,请稍后重试"
    }

    /** 自选页的公开腿账入口：不依赖行情页也能显示源状态行（同一套机制，不是第二套）。 */
    fun publishFavLegs(sym: String, rows: List<LegInfo>) {
        legsBySym[normSym(sym)] = LegBatch(rows, System.currentTimeMillis())
        trimLegs()
        fetching = false
    }

    /** 竞速结束后把逐腿结果按品种记进 [legsBySym]；只透传竞速已算出的结果，不改竞速/熔断行为。 */
    private fun publishLegs(
        sym: String,
        all: List<Pair<String, () -> List<VendorKs>>>,
        r: Race
    ) {
        val byName = r.legs.associateBy { it.name }
        val rows = all.map { (nm, _) ->
            byName[nm] ?: LegInfo(nm, hit = false, failed = false, skipped = true)
        }
        legsBySym[normSym(sym)] = LegBatch(rows, System.currentTimeMillis())
        trimLegs()
    }
    // 每个市场在这里声明唯一行情腿：韩股 Naver、美股 Nasdaq、A 股/港股 Tencent；不设替补源。
    private fun stockLegs(
        sym: String, tf: String, count: Int,
        // wantLive / request sequence / LastDaily controls are Nasdaq-only; Tencent supplies K-lines.
        wantLive: Boolean = false,
        stillCurrent: () -> Boolean = { true },
        /** 辅助取数不得刷新 LastDaily.at（见 [fetchNasdaq] 的 recordLastDaily），否则缓存命中会被误判为「日线更新」。 */
        recordLastDaily: Boolean = true
    ): List<Pair<String, () -> List<VendorKs>>> {
        val ty = symType(sym.trim().uppercase(Locale.US))
        if (ty == "cmdty" || ty == "gold" || ty == "silver") return emptyList()
        // 韩股只有 Naver 一条腿（不设替补源）：大陆出口 HTTP 200、免 Referer、日/周/月齐全且有成交量。
        // 代价：取不到就如实报无源、不换源拼数；收盘价是盘后价（20:34 KST），与 KRX 收盘竞价差 0.1%~0.9%。
        //     来源名显示 `Naver`（"NV" 映射，零 UI 改动）。
        if (ty == "kr") return listOf(
            srcKey("Naver", "kr") to { fetchNaver(sym, tf, count) }
        )
        // A 股与港股同样各只有 Tencent 一条腿；贵金属/大宗不走这里（见 [metalLegs]）。
        if (ty == "ashare" || ty == "hk") return listOf(
            srcKey("Tencent", ty) to { fetchTencent(sym, tf, count) }
        )
        if (ty == "stock") return listOf(
            srcKey("Nasdaq", ty) to {
                fetchNasdaq(sym, tf, count, stillCurrent = stillCurrent,
                    wantLive = wantLive, recordLastDaily = recordLastDaily)
            }
        )
        return emptyList()
    }

    /** 状态行的源名从腿链实取（不写死来源名 = 不编来源）；只取键、不调取数 lambda，零网络零副作用。 */
    fun legNames(sym: String): List<String> {
        val ty = symType(sym)
        val keys = when (ty) {
            "crypto" -> cryptoLegs(sym)                       // 币腿本来就是 VendorKs.v 代号
            "cmdty", "gold", "silver" -> metalLegs(sym, "M", FETCH_N).map { it.first }
            else -> stockLegs(sym, "M", FETCH_N).map { it.first }
        }
        return keys.map { vendorName(it) }
    }

    /** 状态行前缀从真实腿链派生；单腿/多腿统一为「拉取中 · 失败不回退重试」，别再写「竞速」（取数早已是顺序替补）。 */
    fun legsText(sym: String): String {
        val names = legNames(sym)
        if (names.isEmpty()) return "拉取中 · 失败不回退重试"
        val tail = "拉取中 · 失败不回退重试" // 单腿/多腿同义，合并为一支
        return names.joinToString(" / ") + " " + tail
    }

    // 单腿 + 顺序替补（不再竞速）
    fun fetchStocks(
        sym: String, tf: String, count: Int,
        /**
         * 要不要顺带取当日实时价（同域 /info，~1.2 KB）。传 true 的只有行情页与自选页定时刷新；
         * 不显示实时价的链路（本地派生 lightPx、步长阈值、全史最高）一律不传，调了是白花请求。
         */
        wantLive: Boolean = false,
        /** 请求序号闸（行情页传 { seq == reqSeq }）：慢的那轮不许覆盖快的那轮的实时价。 */
        stillCurrent: () -> Boolean = { true },
        /** 见 [fetchNasdaq] 的 recordLastDaily。 */
        recordLastDaily: Boolean = true
    ): List<VendorKs> {
        val n = max(5, min(STEP_BARS, count))
        val prep = fun(v: VendorKs?): VendorKs? {
            if (v == null || v.k.size < 3) return null
            var kk = if (tf == "Q") toQuarterly(v.k) else v.k
            kk = kk.sortedBy { it.t }.takeLast(n)
            return if (kk.size < 3) null else VendorKs(v.v, kk)
        }
        val legs = stockLegs(sym, tf, count, wantLive = wantLive,
            stillCurrent = stillCurrent, recordLastDaily = recordLastDaily)
        if (legs.isEmpty()) throw Exception("该品种没有可用行情源")
        // 反限流：刚失败的源短时不再投；全被熔断时回退到全部腿，否则一腿都不发且没有任何东西来解毒。
        val rest = legs.filter { !srcBadSkip(it.first) && !softSrcSkip(it.first) }
        val pool = if (rest.isNotEmpty()) rest else legs
        // 竞速前置 fetching；try/finally 保证异常路径也复位
        fetching = true
        val win: Race
        try {
            win = raceOk(pool, prep, EM_TIMEOUT_MS + 8000L)
            publishLegs(sym, legs, win)
        } finally {
            fetching = false
        }
        if (win.win != null) return listOf(win.win)
        // 全灭：三类文案一处给（allDeadText）—— 先判「有腿压根没投」的冷却，再分「没有该品种数据 / 源不可达」。
        throw Exception(allDeadText(legs, pool, win.anyNoData))
    }

    // 东财 secid 映射：金银 101.GC00Y/101.SI00Y + 17 种大宗 *00Y；未命中按 105.<code> 走美股。代码原样大写。
    private val EMID = mapOf(
        // 现货贵金属映射（GC00Y/SI00Y）：没有它 emSecid("XAUUSD") 会回落 105.XAUUSD ⟹ push2his 空 ⟹ 步长阈值整条隐藏。
        // 代价：101.GC00Y 是 COMEX 期金、XAUUSD 是现货，两个价格基准不得互相顶替；日后有真现货源先删这两行。
        "XAUUSD" to "101.GC00Y", "XAGUSD" to "101.SI00Y",
        "GC=F" to "101.GC00Y", "SI=F" to "101.SI00Y", "CL00Y" to "102.CL00Y",
        "B00Y" to "112.B00Y", "NG00Y" to "102.NG00Y", "HO00Y" to "102.HO00Y",
        "RB00Y" to "102.RB00Y", "HG00Y" to "101.HG00Y", "PL00Y" to "102.PL00Y",
        "PA00Y" to "102.PA00Y", "ZC00Y" to "103.ZC00Y", "ZW00Y" to "103.ZW00Y",
        "ZS00Y" to "103.ZS00Y", "ZM00Y" to "103.ZM00Y", "ZL00Y" to "103.ZL00Y",
        "ZO00Y" to "103.ZO00Y", "ZR00Y" to "103.ZR00Y", "CT00Y" to "108.CT00Y",
        "SB00Y" to "108.SB00Y"
    )

    // 美股 secid 按交易所探测（105 纳斯达克 / 106 纽交所 / 107 Arca）后缓存；不写死 105，否则纽交所代码整路无源，全不中回落 105.<code>。
    private const val EMMKT_MAX = 512
    private val EMMKT = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun <K, V> trimConcurrentMap(map: java.util.concurrent.ConcurrentHashMap<K, V>, max: Int) {
        while (map.size > max) {
            val key = map.keys.firstOrNull() ?: return
            map.remove(key)
        }
    }

    internal fun emSecid(rawCode: String): String {
        val code = canonicalSym(rawCode)
        EMID[code]?.let { return it }
        EMMKT[code]?.let { return it }
        // 纯数字只可能是 6 位韩股 → 只试 177；探测失败返回 177.<code>，绝不回落 105 把韩股代码当美股查。
        if (Regex("""^\d{6}$""").matches(code)) {
            val sid = "177.$code"
            try {
                val j = JSONObject(get(
                    "https://push2.eastmoney.com/api/qt/stock/get?secid=$sid&fields=f57" +
                        "&ut=fa5fd1943c7b386f172d6893dbfba10b",
                    timeoutMs = EM_TIMEOUT_MS))
                val d = j.optJSONObject("data")
                if (d != null && d.optString("f57").isNotEmpty()) {
                    EMMKT[code] = sid
                    trimConcurrentMap(EMMKT, EMMKT_MAX)
                    return sid
                }
            } catch (_: Exception) {
            }
            return sid
        }
        for (m in listOf("105", "106", "107")) {
            val sid = "$m.$code"
            try {
                val j = JSONObject(get(
                    "https://push2.eastmoney.com/api/qt/stock/get?secid=$sid&fields=f57" +
                        "&ut=fa5fd1943c7b386f172d6893dbfba10b",
                    timeoutMs = EM_TIMEOUT_MS))
                val d = j.optJSONObject("data")
                if (d != null && d.optString("f57").isNotEmpty()) {
                    EMMKT[code] = sid
                    trimConcurrentMap(EMMKT, EMMKT_MAX)
                    return sid
                }
            } catch (_: Exception) {
            }
        }
        return "105.$code"
    }

    /** Tencent market code: A shares keep SH/SZ/BJ prefixes; HK numeric codes are five-digit padded. */
    internal fun tencentSymbol(sym: String): String? {
        val code = canonicalSym(sym)
        return when (symType(code)) {
            "ashare" -> code.lowercase(Locale.US)
            "hk" -> {
                val digits = if (code.startsWith("HK")) code.drop(2) else code
                if (digits.isEmpty() || digits.any { !it.isDigit() }) null
                else "hk" + digits.padStart(5, 48.toChar())
            }
            else -> null
        }
    }

    private fun tencentPeriod(tf: String): String = when (tf.uppercase(Locale.US)) {
        "D" -> "day"
        "W" -> "week"
        "M", "Q" -> "month"
        else -> throw EmNoDataException("腾讯不支持该 K 线周期")
    }

    /** 腾讯第 7 列：数字=成交额；空串 / JSON 对象（港股分红回购、A 股除权）= 无金额，不丢行；
     *  其它文本=坏行，回 NaN 交给下方 isFinite 校验丢掉。 */
    private fun tencentAmount(raw: Any?): Double {
        if (raw == null || raw === JSONObject.NULL) return 0.0
        if (raw is Number) return raw.toDouble()
        if (raw is JSONObject || raw is JSONArray) return 0.0
        val s = raw.toString().trim()
        if (s.isEmpty()) return 0.0
        return s.toDoubleOrNull() ?: Double.NaN
    }

    /** Prefer Tencent qfq rows; fall back to day rows when Tencent omits qfq (A/H payloads vary). */
    internal fun parseTencentKlines(payload: String, sym: String, tf: String): List<VendorKs> {
        val code = tencentSymbol(sym) ?: return emptyList()
        val period = try { tencentPeriod(tf) } catch (_: Exception) { return emptyList() }
        val item = try {
            JSONObject(payload).optJSONObject("data")?.optJSONObject(code)
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        // Tencent 对部分 A/H 品种只回 day 不回 qfqday（如 sh688825）：缺 qfq 数组不等于缺源。
        val rows = item.optJSONArray("qfq$period")
            ?: item.optJSONArray(period)
            ?: return emptyList()
        val bars = ArrayList<KLine>(rows.length())
        for (i in 0 until rows.length()) {
            val row = rows.optJSONArray(i) ?: continue
            if (row.length() < 6) continue
            val t = parseNasdaqDate(row.optString(0).trim().take(10))
            val o = row.optString(1).toDoubleOrNull() ?: continue
            val c = row.optString(2).toDoubleOrNull() ?: continue
            val h = row.optString(3).toDoubleOrNull() ?: continue
            val l = row.optString(4).toDoubleOrNull() ?: continue
            val v = row.optString(5).toDoubleOrNull() ?: continue
            // 腾讯第 7 列不一定是金额：港股放「分红/回购」对象，A 股放除权说明。
            // 按「非数字=坏行」丢会把港股 501 根砍到 245 根（步长阈值需 401 根 ⟹ 永远算不出来）。
            val amount = if (row.length() > 6) tencentAmount(row.opt(6)) else 0.0
            if (t == 0L || !listOf(o, c, h, l, v, amount).all { it.isFinite() } ||
                o <= 0.0 || c <= 0.0 || h <= 0.0 || l <= 0.0 || v < 0.0 || amount < 0.0
            ) continue
            bars.add(KLine(t, o, h, l, c, v, amount))
        }
        if (bars.size < 3) return emptyList()
        bars.sortBy { it.t }
        return listOf(VendorKs("Tencent", bars))
    }

    fun fetchTencent(sym: String, tf: String, count: Int, timeoutMs: Int = 10000): List<VendorKs> {
        val code = tencentSymbol(sym) ?: throw EmNoDataException("腾讯不支持该股票代码")
        val period = tencentPeriod(tf)
        val n = max(5, min(STEP_BARS, count))
        val requestCount = if (tf.uppercase(Locale.US) == "Q") min(n * 3, 640) else n
        val url = "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param=" +
            "$code,$period,,,$requestCount,qfq"
        val body = get(url, accept = "application/json", timeoutMs = timeoutMs)
        val res = parseTencentKlines(body, sym, tf).ifEmpty {
            throw EmNoDataException("腾讯未返回足够的 K 线")
        }
        // 只有日线批次的末根是「数据日期」；周/月/季批次的末根是桶起点，拿来印日期会说早了几天。
        if (tf.uppercase(Locale.US) == "D") res.firstOrNull()?.k?.lastOrNull()?.let { putCnDailyT(sym, it.t) }
        return res
    }

    // 东财 push2his（secid 见 EMID，未命中走 emSecid 探测）：行 = date,open,close,high,low,volume,amount（oc 在 hl 前）。
    // Q 取 3 倍月数 min(n*3,300) 供 toQuarterly 合成；v 取份额成交量，qv 取金额。
    fun fetchEastmoney(sym: String, tf: String, count: Int, timeoutMs: Int = 10000): List<VendorKs> {
        val code = canonicalSym(sym)
        val secid = emSecid(code) // EMID 优先 → 105/106/107 探测并缓存
        val n = max(5, min(STEP_BARS, count))
        val mq = if (tf == "Q") min(n * 3, 300) else n
        // 周期映射：D=101 日、W=102 周、M=103 月、Q=103（月线取回后由本函数末尾 toQuarterly 合成季）。
        // 不要用 throw：loadWin() 那条路径没被 try 包住，未捕获异常会把整屏打白。
        // else 是兜底不是等价：新周期必须先在这里加分支，否则静默拿到月线（步长阈值的 "D" 曾落到月线）。
        val klt = when (tf) {
            "D" -> "101"   // 日线：源原生。缺这一档会把「过去 200 日涨跌幅」算成 240 根月线口径
            "W" -> "102"   // 周线：源原生
            "M" -> "103"   // 月线：源原生
            "Q" -> "103"   // 季线：取月线后由本函数末尾 toQuarterly 三月合成 —— 不是静默降级
            else -> "103"  // 兜底(历史遗留周期码)，见上
        }
        val j = JSONObject(get(
            "https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=$secid&klt=$klt&fqt=1&lmt=$mq&end=20500000" +
                "&fields1=f1,f2,f3,f4,f5,f6,f7,f8&fields2=f51,f52,f53,f54,f55,f56,f57,f58" +
                "&ut=f057cbcbce2a86e2866ab8877db1d059&forcect=1",
            timeoutMs = timeoutMs))
        val klines = j.optJSONObject("data")?.optJSONArray("klines") ?: JSONArray()
        val out = mutableListOf<KLine>()
        for (i in 0 until klines.length()) {
            val p = klines.optString(i, "").split(",")
            if (p.size < 7) continue
            val t = parseNasdaqDate(p[0].trim().take(10))
            val o = p[1].toDoubleOrNull() ?: 0.0
            val c = p[2].toDoubleOrNull() ?: 0.0
            val h = p[3].toDoubleOrNull() ?: 0.0
            val l = p[4].toDoubleOrNull() ?: 0.0
            val v = p[5].toDoubleOrNull() ?: 0.0
            val amt = p[6].toDoubleOrNull() ?: 0.0
            if (t == 0L || !(h > 0)) continue
            out.add(KLine(t, o, h, l, c, v, amt))
        }
        out.sortBy { it.t }
        if (out.size < 3) throw EmNoDataException("行情拉取失败(网络或品种名不对)")
        val ks = if (tf == "Q") toQuarterly(out) else out
        return listOf(VendorKs("ED", ks.takeLast(n)))
    }

    // 贵金属/大宗统一走东财：黄金 = 101.GC00Y、白银 = 101.SI00Y（COMEX 白银）、大宗 = 各 *00Y。
    /** 源名从 [fetchMetals] 提取（贵金属/大宗均为东财），取数与状态行共用这一处源名。 */
    private fun metalLegs(
        sym: String, tf: String, count: Int, timeoutMs: Int = 10000
    ): List<Pair<String, () -> List<VendorKs>>> {
        val ty = symType(sym.trim().uppercase(Locale.US))
        // 白银固定用取数键 SI=F ⟹ secid 必落 101.SI00Y（屏上名 XAGUSD 也在 EMID，两者等价）。
        val key = if (ty == "silver") "SI=F" else sym
        return listOf(
            srcKey("东财", ty) to { fetchEastmoney(key, tf, count, timeoutMs) }
        )
    }

    fun fetchMetals(sym: String, tf: String, count: Int, timeoutMs: Int = 10000): List<VendorKs> {
        val n = max(5, min(STEP_BARS, count))
        val prep = fun(v: VendorKs?): VendorKs? {
            if (v == null || v.k.size < 3) return null
            var kk = if (tf == "Q") toQuarterly(v.k) else v.k
            kk = kk.sortedBy { it.t }.takeLast(n)
            return if (kk.size < 3) null else VendorKs(v.v, kk)
        }
        // 贵金属/大宗单源：白银也走东财（COMEX 白银 101.SI00Y，日线带成交量 ⟹ VPVR 可用）。
        // 失败就如实报无源，不塞残缺备用源。
        val legs = metalLegs(sym, tf, count, timeoutMs)
        val rest = legs.filter { !srcBadSkip(it.first) && !softSrcSkip(it.first) }
        val pool = if (rest.isNotEmpty()) rest else legs // 同 fetchStocks:全软熔断也全试，不只保第一腿
        // 竞速前置 fetching；try/finally 保证异常路径也复位
        fetching = true
        val win: Race
        try {
            win = raceOk(pool, prep, timeoutMs.toLong() + 8000L)
            publishLegs(sym, legs, win)
        } finally {
            fetching = false
        }
        if (win.win != null) return listOf(win.win)
        // 文案三类一处给（与 fetchStocks 同源，不各写一份）
        throw Exception(allDeadText(legs, pool, win.anyNoData))
    }

    /**
     * 口径：400 个日涨跌幅（不是 400 根收盘）⟹ 需 401 根收盘，降序取第 40 大；BTC 第 20 大，大宗/贵金属第 30 大。
     * 勿读成「最近 400 根收盘」：那样只有 399 个涨跌幅，名次会偏小（hk01810 差 1 格）。
     */
    private const val STEP_CLOSES = 401
    private const val STEP_CHANGES = STEP_CLOSES - 1
    private const val STEP_RANK = 40
    /** BTC 专属（base=BTC 的交易对）：同样 400 个绝对日涨跌幅，降序取第 20 大。 */
    private const val STEP_RANK_BTC = 20
    /** 大宗商品与贵金属（cmdty/gold/silver）：同样 400 个绝对日涨跌幅，降序取第 30 大。 */
    private const val STEP_RANK_CMTY = 30
    /** 取数按 500 根请求，给 401 根收盘留节假日余量；常规调用仍传 FETCH_N=240。 */
    private const val STEP_BARS = 500

    fun stepThreshold(closes: List<Double>?, rank: Int = STEP_RANK): Double? {
        if (closes == null || closes.size < STEP_CLOSES) return null
        val c = closes.takeLast(STEP_CLOSES)
        val a = ArrayList<Double>(STEP_CHANGES)
        for (i in 1 until c.size) {
            val p = c[i - 1]
            if (p <= 0.0) return null
            a.add(abs(c[i] / p - 1.0))
        }
        a.sortDescending()
        val picked = a[rank - 1]
        return if (picked > 0.0) picked else null
    }

    /** BTC 专属口径（base=BTC，如 BTCUSDT/BTCUSD）；ETHBTC 这类 BTC 计价对不算 BTC。 */
    fun isBtcStepSymbol(sym: String): Boolean =
        symType(sym) == "crypto" && splitBaseQuote(sym).first == "BTC"

    /** 大宗与贵金属：cmdty（*00Y）/ gold（XAU 等）/ silver（XAG 等）。 */
    fun isCommodityStepSymbol(sym: String): Boolean = when (symType(sym)) {
        "cmdty", "gold", "silver" -> true
        else -> false
    }

    private fun stepRank(sym: String): Int = when {
        isBtcStepSymbol(sym) -> STEP_RANK_BTC
        isCommodityStepSymbol(sym) -> STEP_RANK_CMTY
        else -> STEP_RANK
    }

    /**
     * 阈值专用日线收盘（不受图表周期影响）：走现役单腿链、不新增数据源、不加第二腿；需 ≥401 个收盘。
     */
    fun stepCloses(sym: String): List<Double>? {
        val code = canonicalSym(sym)
        if (code.isEmpty()) return null
        val ty = symType(code)
        if (ty == "crypto") {
            // Binance 现货日线 limit=500（≤ 官方单包上限 1000），取收盘 k[4]
            return try {
                val rows = JSONArray(
                    get("https://data-api.binance.vision/api/v3/klines?symbol=" +
                        URLEncoder.encode(code, "UTF-8") + "&interval=1d&limit=500",
                        null, uaRnd(), 9000))
                val cs = ArrayList<Double>(rows.length())
                for (i in 0 until rows.length()) {
                    val k = rows.optJSONArray(i) ?: continue
                    val v = k.optDouble(4, 0.0)
                    if (v > 0.0) cs.add(v)
                }
                if (cs.size < STEP_CLOSES) return null
                cs
            } catch (_: Exception) { null }
        }
        // 其它：复用现役单腿链，周期固定日线、条数 500（要 401 根收盘才够 400 个日涨跌幅）。
        val legs: List<Pair<String, () -> List<VendorKs>>> = try {
            // 辅助日线不得刷新 LastDaily.at，否则缓存命中被误判为「日线更新」。
            stockLegs(code, "D", STEP_BARS, recordLastDaily = false)
        } catch (_: Exception) { emptyList() }
        val all = if (legs.isEmpty()) {
            if (ty == "cmdty" || ty == "gold" || ty == "silver") {
                // 白银与黄金/大宗同源（东财 101.SI00Y / 101.GC00Y）；与 fetchMetals 共用同一 srcKey 熔断。
                listOf(srcKey("东财", ty) to { fetchEastmoney(code, "D", STEP_BARS, EM_TIMEOUT_MS) })
            }
            else emptyList()
        } else legs
        if (all.isEmpty()) return null
        // 熔断过滤：刚失败/刚空响应的腿本轮不再白打；全被熔断时仍按「全试」回退（与 fetchStocks/fetchMetals 同一语义）。
        val rest = all.filter { !srcBadSkip(it.first) && !softSrcSkip(it.first) }
        val pool = if (rest.isNotEmpty()) rest else all
        // 借 raceOk 的 prep 当「收盘数组信封」用，不改 raceOk 本身；null 与空列表必须分开，上层才知道该不该 30 秒后重试。
        var bestBars = 0
        val prep = fun(v: VendorKs?): VendorKs? {
            val cs = v?.k?.map { it.c } ?: return null
            if (cs.size > bestBars) bestBars = cs.size
            return if (cs.size >= STEP_CLOSES) v else null
        }
        val r = raceOk(pool, prep, EM_TIMEOUT_MS + 8000L)
        val ks = r.win?.k
        // 数据到手但不足 → 空列表；null 只留给「压根没取到」。
        if (ks == null) return if (bestBars > 0) emptyList() else null
        if (ks.size < STEP_CLOSES) return emptyList()
        return ks.map { it.c }
    }

    // 缓存：成功 5min / 失败 30s / 在途去重；只用时间戳判据，不起后台任务、不加定时器。
    private const val STEPTD_MAX = 256
    private val STEPTD = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val STEPPEND = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private class StepT(val r: Double?, val t: Long, val ok: Boolean)

    private fun stepKey(sym: String): String {
        val code = canonicalSym(sym)
        return symType(code) + ":" + code
    }

    /**
     * 步长阈值结果必须带 why：否则「正在取」「网络不通」「日线不够」在屏上长得一模一样（都是那行不见了）。
     * @param why 原因文案；空串 = 一切正常，非空时界面应显示它而不是隐藏那一行。
     */
class StepR(val v: Double?, val why: String) {
        companion object {
        fun ok(v: Double) = StepR(v, "")
        /** 没取到（断网 / 限断 / 所有腿都失败）—— 这是**会好**的一类，值得短 TTL 重试。 */
        fun noSource() = StepR(null, "—无源")
        /** 数据到了但根数不够 —— 这是**稳定结论**，重试也没用，24 小时不用再问。 */
        fun tooFew(bars: Int) = StepR(null, "—日线 $bars 根，不足 401")
        fun pending() = StepR(null, "—取数中")
    }
    }

    /**
     * 区分「压根没取到」与「取到了但根数不够」：前者 ok=false（30s 后允许重试），后者 ok=true（24h 结论稳定）。
     */
    private fun stepCompute(code: String): StepR {
        return try {
            val cs = stepCloses(code)
            val v = stepThreshold(cs, stepRank(code))
            // 只有数据真到手（含「到手但不够」）才按 24h 缓存；一条腿都没成必须 ok=false，让 30s 失败 TTL 生效。
            STEPTD[stepKey(code)] = StepT(v, System.currentTimeMillis(), cs != null)
            trimConcurrentMap(STEPTD, STEPTD_MAX)
            when {
                v != null -> StepR.ok(v)
                cs != null && cs.size >= STEP_CLOSES -> StepR.noSource() // 数据够但算不出：显式无源
                cs != null -> StepR.tooFew(cs.size)
                else -> StepR.noSource()
            }
        } catch (_: Exception) {
            STEPTD[stepKey(code)] = StepT(null, System.currentTimeMillis(), false)
            trimConcurrentMap(STEPTD, STEPTD_MAX)
            StepR.noSource()
        }
    }


    /** 阈值「一天」的键：本地日历日，跨天即失效。 */
    private fun stepDay(): String = java.time.LocalDate.now().toString()
    private const val STEP_TTL_OK = 24L * 60 * 60 * 1000

    /**
     * 异步取（UI 用，在途只发一次）。当天无值先回最近一次成功值，后台再刷；取失败也回旧值而不是 null，别把屏上已有的数抹掉。
     */
    /** 只读已落盘的阈值（当天值优先，其次最近一次成功值）；供自选页排序，绝不触发网络。 */
    fun stepThresholdCached(sym: String): Double? {
        val code = canonicalSym(sym)
        if (code.isEmpty()) return null
        return MktSave.stepLoad(code, stepDay()) ?: MktSave.stepLoadLast(code)
    }

    fun stepThresholdAsync(sym: String, cb: (StepR) -> Unit) {
        val code = canonicalSym(sym)
        if (code.isEmpty()) { cb(StepR.noSource()); return }
        val day = stepDay()
        MktSave.stepLoad(code, day)?.let { cb(StepR.ok(it)); return }   // ① 当天已算过:直接回,连内存都不碰
        val key = stepKey(code)
        // ② 最近一次成功值：只当兜底，永远让位给当天的数。
        val stale = MktSave.stepLoadLast(code)
        if (STEPPEND.containsKey(key)) { cb(if (stale != null) StepR.ok(stale) else StepR.pending()); return }   // 在途:不重复发
        val h = STEPTD[key] as? StepT
        val now = System.currentTimeMillis()
        // 内存记着「当天取过但没算出来」时，也要回退旧值。
        if (h != null && now - h.t < (if (h.ok) STEP_TTL_OK else 30_000L)) {
            cb(if (h.r != null) StepR.ok(h.r) else if (stale != null) StepR.ok(stale) else StepR.pending()); return
        }
        cb(if (stale != null) StepR.ok(stale) else StepR.pending())   // ③ 先把旧值放上屏，没有就告诉界面"正在取"
        STEPPEND[key] = true
        Thread {
            val r = stepCompute(code)
            STEPPEND.remove(key)
            if (r.v != null) MktSave.stepSave(code, day, r.v)
            // ⚠ ④ 取不到就回旧值，**不是回 null** —— 别把屏上已经有的数抹掉。
  cb(if (r.v != null) r else if (stale != null) StepR.ok(stale) else r)
        }.start()
    }

    // 预测价：加密 ×1.20、cmdty/gold/silver ×1.10；股票走机构目标均价（fetchTgt），不在此列。
    // 基准 = 全时段盘中最高（不是屏上 20 根、也不是近 260 根日线），倍率不受窗口口径影响。
    //   现改为 **全时段盘中最高**，取数走 **月线**（见 [allTimeHigh]）。
    fun predTarget(sym: String): Double? {
        val code = canonicalSym(sym)
        if (code.isEmpty()) return null

        //   股票仍走机构目标价，不进这条。
        val mul = when (symType(code)) {
            "crypto" -> 1.20
            "cmdty", "gold", "silver" -> 1.10
            else -> return null                       // 股票等走 fetchTgt
        }
        val day = java.time.LocalDate.now().toString()
        // 顺序：当天缓存 → 重算 → 昨天缓存兜底；兜底只为月线取数失败时整行不消失。
        MktSave.predLoad(code, day)?.let { return it }
        val prevDay = java.time.LocalDate.now().minusDays(1).toString()

        val hi = allTimeHigh(code)
        if (hi != null && hi > 0.0) {
            val v = hi * mul
            MktSave.predSave(code, day, v)
            return v
        }
        return MktSave.predLoad(code, prevDay)
    }

    /**
     * 全时段盘中最高价：取月线 high 的最大值 —— 与逐根日线取 max 数学等价，请求量却小一个量级；取不到返回 null，不编数。
     */
    private fun allTimeHigh(sym: String): Double? {
        val code = canonicalSym(sym)
        if (code.isEmpty()) return null
        val ty = symType(code)
        try {
            // 币安现货月线（interval=1M）：一次拉全，无分页
            if (ty == "crypto") {
                val rows = JSONArray(get(
                    "https://data-api.binance.vision/api/v3/klines?symbol=" +
                        URLEncoder.encode(code, "UTF-8") + "&interval=1M&limit=500",
                    null, uaRnd(), 9000))
                var best = 0.0
                for (i in 0 until rows.length()) {
                    val k = rows.optJSONArray(i) ?: continue
                    val h = k.optDouble(2, 0.0)        // k[2] = high
                    if (h > best) best = h
                }
                return if (best > 0.0) best else null
            }
            // 商品/其余：复用现役腿的月线（不新增数据源）；月线 240 根 ≈ 20 年，覆盖上市至今高点。
            val vs = when (ty) {
                "gold" -> fetchMetals("GC=F", "M", FETCH_N)
                "silver" -> fetchMetals("SI=F", "M", FETCH_N)
                "cmdty" -> fetchMetals(code, "M", FETCH_N)
                else -> fetchStocks(code, "M", FETCH_N, recordLastDaily = false)
            }
            var best = 0.0
            for (v in vs) for (r in v.k) if (r.h > best) best = r.h
            return if (best > 0.0) best else null
        } catch (_: Exception) {
            // 月线取全史失败时用已落盘留底算 ATH（不发新请求）：窗口只≈一年、可能偏低，但优于整行消失。
            // 键写死 "D"，所以只有日线档留底能兜住（saved() 只复用同周期）。
            //     「落盘是日线档」的口径一致（否则会把别的周期也算进来，却仍按日线标注）。
            val saved = runCatching {
                MktSave.saved(MktCache.key(code, "D", FETCH_N))
            }.getOrNull()
            if (saved != null && saved.isNotEmpty()) {
                val ks = MktData.aggregate(saved).ks
                val best = ks.mapNotNull { if (it.h > 0) it.h else null }.maxOrNull()
                if (best != null && best > 0.0) return best
            }
            return null
        }
    }

    // ===== exchange/time：纯展示，不取数，不新增请求 =====
    fun tfName(tf: String): String = when (tf) {"W" -> "周线"; "Q" -> "季线"; "D" -> "日线"; else -> "月线" }
    fun marketPhase(): String {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("GMT-4"))
        val min = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        val dow = cal.get(java.util.Calendar.DAY_OF_WEEK)
        return when {
            dow == java.util.Calendar.SATURDAY || dow == java.util.Calendar.SUNDAY -> "closed"
            min < 570 -> "pre"
            min < 960 -> "open"
            min < 1140 -> "post"
            else -> "closed"
        }
    }
    fun vendorName(v: String): String {
        // 腿名是「源|市场」内部键，上屏前必须剥掉 `|市场`；"EM"/"BN" 这类不含 '|' 的无副作用。
        //   ⚠ 对"非腿名"（"EM"/"BN" 这类 VendorKs.v）无副作用：它们本来就不含 '|'。
        val base = v.substringBefore('|')
        return when (base) {
            "BN" -> "Binance"
            "NQ" -> "Nasdaq"
            "NV" -> "Naver"
            "ED" -> "东方财富"
            else -> base
        }
    }

    // 股票多源按份额成交量选优（股数口径，可直接比 Σv）
    fun pickStockWinner(vs: List<VendorKs>): VendorKs =
        vs.maxByOrNull { v -> v.k.sumOf { it.v } }!!

    // 内存缓存一个刷新周期，key = 品种|周期|根数
    object MktCache {
        private data class E(val vs: List<VendorKs>, val at: Long)
        private const val TTL = PULL_CYCLE_MS

        /** 内存 K 线缓存有效期 = [PULL_CYCLE_MS]；别在别处再抄一个数字，抄一份就会各自漂移。 */
        internal val ttlMs: Long get() = TTL
        private val map = LinkedHashMap<String, E>(16, 0.75f, true)

        private fun canonicalCacheKey(k: String): String {
            val sym = k.substringBefore("|")
            val u = canonicalSym(sym)
            return if (sym == u) k else u + k.substring(sym.length)
        }

        // 缓存键必须带汇率：汇率变了键就变，强制重抓，不沿用旧美元价。
        // 手动拆股刻意不进这个键：缓存里是复权前的数据、拆股在 aggregate 里现算，带进去只会每改一条就作废缓存、白打请求。
        fun key(sym: String, tf: String, n: Int): String {
            val u = canonicalSym(sym)
            return u + "|" + tf + "|" + n + "@" + FX.keyRate(u)
        }

        fun get(k: String): List<VendorKs>? = getSnapshot(k)?.values

        /** 原子缓存值 + 创建时刻；消费方必须用 getSnapshot 一次取全。 */
        internal data class Snapshot(val values: List<VendorKs>, val at: Long)

        @Synchronized
        internal fun getSnapshot(k: String): Snapshot? {
            val ck = canonicalCacheKey(k)
            val e = map[ck] ?: return null
            if (System.currentTimeMillis() - e.at > TTL) {
                map.remove(ck)
                return null
            }
            return Snapshot(e.vs, e.at)
        }

        @Synchronized
        fun put(k: String, vs: List<VendorKs>) {
            map[canonicalCacheKey(k)] = E(vs, System.currentTimeMillis())
            // 容量 40：与 MktSave.MAX(40) 取齐，且真机自选就有 28 个品种（旧上限 20 比品种数还小，白废内存复用、放大重拉量）。
            while (map.size > 40) {
                map.remove(map.keys.first())
            }
        }
    }

    // 落盘留底：内存 MktCache 一死（杀进程/改根数换键）就没了，这是「不切源」下唯一的兜底。
    // 键 gridcalc_mk_v1，上限 40 个品种；每根压 t/o/h/l/c/v、qv 置 0；_u=1 表示已是美元价别再折；
    // 新数据删同品种旧留底、超 40 按最旧丢；读写全程 try/catch —— 存不下就算了，绝不影响取数。
    object MktSave {
        private const val SP = "gridcalc_mk_v1"
        private const val MAX = 40
        private val lock = Any()
        private var app: Context? = null
        // 把升级前的天然气别名留底迁到唯一规范键 NG00Y
        @Volatile private var rawNgMigrationDone = false

        fun attach(c: Context) {
            if (app == null) app = c.applicationContext
        }

        // 键形如 AAPL|M|20@1.0：品种取第一段、周期取第二段（store()/saved() 直接从 ck 取）
        private fun symOf(ck: String) = canonicalSym(ck.substringBefore('|'))
        private fun tfOf(ck: String): String = ck.split('|').getOrNull(1)?.trim() ?: ""

        /** 读取持久化品种值，并把升级前的天然气别名键一次迁到 NG00Y。 */
        private fun prefValue(sp: String, sym: String): String? {
            val a = app ?: return null
            val p = a.getSharedPreferences(sp, Context.MODE_PRIVATE)
            val key = canonicalSym(sym)
            p.getString(key, null)?.let { return it }
            if (key != "NG00Y") return null
            for (legacy in GAS_LEGACY) {
                val value = p.getString(legacy, null) ?: continue
                p.edit().putString(key, value).remove(legacy).apply()
                return value
            }
            return null
        }

        // 阈值每天只更新一次，必须落盘：只做内存 TTL 的话杀进程再开就重算，屏上会无故跳一次。
        // 键 v2：口径 = 401 根日收盘 → 400 个绝对日涨跌 → 第 40 大；换键让旧口径值当天即作废重算。
        private const val SP_STEP = "gridcalc_step_v2"
        // BTC 改第 20 大后必须作废第 30 大与 v2 旧值；单独换键，其它品种缓存不动。
        private const val SP_STEP_BTC = "gridcalc_step_btc20"
        // 大宗/贵金属改第 30 大后必须作废 v2 的第 40 大旧值；单独换键，股票与 BTC 缓存不动。
        private const val SP_STEP_CMTY = "gridcalc_step_cmdty30"
        private fun stepSp(sym: String): String = when {
            isBtcStepSymbol(sym) -> SP_STEP_BTC
            isCommodityStepSymbol(sym) -> SP_STEP_CMTY
            else -> SP_STEP
        }
        // 键 v2：口径换成全时段盘中最高；不换键旧值会顶着新代码压屏，要等明天才重算。
        private const val SP_PRED = "gridcalc_pred_v2"

        fun stepSave(sym: String, day: String, v: Double) = dayPut(stepSp(sym), sym, day, v)
        fun stepLoad(sym: String, day: String): Double? = dayGet(stepSp(sym), sym, day)

    /**
     * 最近一次成功算出的值（不限当天）：当天取数失败时用它代替 null，屏上不至于「无」。
     * payload 从「日期|值」变「日期|值|旧日期|旧值」—— 只多留一条、占用同量级；老格式两段照样能读。
     */
        fun stepLoadLast(sym: String): Double? = lastGet(stepSp(sym), sym)

        /** 只取 payload 第一段值，不管是哪天的。 */
        private fun lastGet(sp: String, sym: String): Double? {
            return try {
                val s = prefValue(sp, sym) ?: return null
                val p = s.split('|')
                if (p.size < 2) return null
                p[1].toDoubleOrNull()
            } catch (_: Exception) { null }
        }

        fun predSave(sym: String, day: String, v: Double) = dayPut(SP_PRED, sym, day, v)
        fun predLoad(sym: String, day: String): Double? = dayGet(SP_PRED, sym, day)

        /** 写入：把上一条顺移成旧值（第三段），新值写前两段；同日重算不移动。 */
        private fun dayPut(sp: String, sym: String, day: String, v: Double) {
            try {
                val a = app ?: return
                val k = canonicalSym(sym)
                val ed = a.getSharedPreferences(sp, Context.MODE_PRIVATE).edit()
                val old = prefValue(sp, sym)
                val payload = if (old != null) {
                    val p = old.split('|')
                    // 只有旧的确实是另一天才留下，否则沿用旧记录里的第三段
                    val prev = if (p.size >= 2 && p[0] != day) "${p[0]}|${p[1]}"
                    else if (p.size >= 4) "${p[2]}|${p[3]}"
                    else null
                    if (prev != null) "$day|$v|$prev" else "$day|$v"
                } else "$day|$v"
                ed.putString(k, payload).apply()
            } catch (_: Exception) {
            }
        }

        /** 认当天与前一天两档；跨天即失效 ⟹ 下一次调用自然重算，这就是「每天更新一次」。 */
        private fun dayGet(sp: String, sym: String, day: String): Double? {
            return try {
                val s = prefValue(sp, sym) ?: return null
                val p = s.split('|')
                // 两段与四段都要认：dayPut 从第二天起写的是四段，只认两段会让四段永远 miss ⟹ 每次调用都重新联网。
                // 先看当天档（p[0]/p[1]），再看顺移进来的前一天档（p[2]/p[3]）。
                when {
                    p.size >= 2 && p[0] == day -> p[1].toDoubleOrNull()
                    p.size >= 4 && p[2] == day -> p[3].toDoubleOrNull()
                    else -> null
                }
            } catch (_: Exception) { null }
        }

        private fun readAll(): JSONObject {
            return try {
                val a = app ?: return JSONObject()
                val s = a.getSharedPreferences(SP, Context.MODE_PRIVATE).getString("all", null)
                val o = if (s.isNullOrEmpty()) JSONObject() else JSONObject(s)
                if (!rawNgMigrationDone) synchronized(lock) {
                    if (!rawNgMigrationDone) {
                        var migrated = false
                        for (legacy in GAS_LEGACY) {
                            val raw = o.optJSONObject(legacy) ?: continue
                            // 新键已有数据时保留新键；否则把旧值迁过去，免得升级后丢留底
                            if (o.optJSONObject("NG00Y") == null) o.put("NG00Y", raw)
                            o.remove(legacy)
                            migrated = true
                        }
                        rawNgMigrationDone = if (migrated) writeAll(o) else true
                    }
                }
                o
            } catch (_: Exception) {
                JSONObject() // 解析失败一律当「没有留底」，不崩
            }
        }

        private fun writeAll(o: JSONObject): Boolean {
            return try {
                val a = app ?: return false
                a.getSharedPreferences(SP, Context.MODE_PRIVATE)
                    .edit().putString("all", o.toString()).apply()
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun toJson(vs: List<VendorKs>): JSONArray {
            val out = JSONArray()
            for (v in vs) {
                if (v.k.isEmpty()) continue
                val arr = JSONArray()
                for (k in v.k) {
                    arr.put(JSONObject().apply {
                        put("t", k.t); put("o", k.o); put("h", k.h)
                        put("l", k.l); put("c", k.c); put("v", k.v)
                        put("qv", 0)
                        put("_u", 1) // _u=1 表示已是美元价
                    })
                }
                out.put(JSONObject().apply { put("v", v.v); put("k", arr) })
            }
            return out
        }

        /** 取某品种留底：按品种取（完整键含根数/汇率，改根数就换键，按完整键取会让兜底失效）。
         *  ⚠ 周期必须校验：条目 tf 与请求 tf 不一致一律当没有留底（缺 tf 的旧条目同样不算），让调用方真抓一次。
         */
        fun saved(ck: String): List<VendorKs>? {
            return try {
                val sym = symOf(ck)
                val tf = tfOf(ck)
                val o = readAll()
                val e = o.optJSONObject(sym) ?: return null
                if (e.optString("tf", "") != tf) return null
                val arr = e.optJSONArray("vs")
                if (arr == null || arr.length() == 0) return null
                val out = mutableListOf<VendorKs>()
                for (i in 0 until arr.length()) {
                    val vo = arr.optJSONObject(i) ?: continue
                    val ka = vo.optJSONArray("k") ?: continue
                    val ks = mutableListOf<KLine>()
                    for (j in 0 until ka.length()) {
                        val oo = ka.optJSONObject(j) ?: continue
                        ks.add(KLine(
                            t = oo.optLong("t"), o = oo.optDouble("o"), h = oo.optDouble("h"),
                            l = oo.optDouble("l"), c = oo.optDouble("c"), v = oo.optDouble("v"),
                            qv = 0.0, usd = true // _u=1 → usd=true，读回不再二次折算
                        ))
                    }
                    if (ks.isNotEmpty()) out.add(VendorKs(vo.optString("v"), ks))
                }
                if (out.isEmpty()) null
                // 陈旧留底不上屏：相邻两根间距超过阈值（月 400 天 / 周 200 天 / 日 60 天）就不是本品种连续序列，当没有留底。
                // 宁可如实说没有，也不拿另一只票的历史当缓存画上去。
                //     不同根数；本条判的是**序列本身跨了另一支票**（13 年空洞）。
                else if (out.any { v -> maxGapMs(v.k) > gapLimitOf(tf) }) null
                else out
            } catch (_: Exception) {
                null
            }
        }

        /** 相邻两根的最大间隔（毫秒）：留底读回时的完整性判据。 */
        private fun maxGapMs(ks: List<KLine>): Long {
            var g = 0L
            val s = ks.sortedBy { it.t }
            for (i in 1 until s.size) g = max(g, s[i].t - s[i - 1].t)
            return g
        }

        /** 「陈旧上市线」阈值：月线 400 天 / 周线 200 天 / 日线 60 天 —— 全仓只此一处口径。 */
        private fun gapLimitOf(tf: String): Long =
            when (tf) { "D" -> 60L; "W" -> 200L; else -> 400L } * 86_400_000L

        /** 抓成功后写入留底。 */
        fun store(ck: String, vs: List<VendorKs>) {
            try {
                val sym = symOf(ck)
                // 周期随留底一起存：读回要校验；缺 tf 的旧条目视为不匹配（重抓一次，之后带上 tf）。
                val tf = tfOf(ck)
                val arr = toJson(vs)
                if (arr.length() == 0) return
                synchronized(lock) {
                    val o = readAll()
                    // 新数据进来删掉同品种旧留底（键只按品种存，同键即覆盖）
                    for (k in o.keys().asSequence().toList()) if (symOf(k) == sym) o.remove(k)
                    o.put(sym, JSONObject().apply {
                        put("vs", arr); put("tf", tf); put("t", System.currentTimeMillis())
                    })
                    // 只留 40 条，超了按最旧的丢
                    val ks = o.keys().asSequence().toList()
                    if (ks.size > MAX) {
                        val byT = ks.sortedBy { o.optJSONObject(it)?.optLong("t") ?: 0L }
                        for (k in byT.take(ks.size - MAX)) o.remove(k)
                    }
                    writeAll(o)
                }
            } catch (_: Exception) {
            }
        }
        /**
         * 缓存年龄（毫秒），给「展示 … 缓存数据（3 小时前）」用；只读不写。
         * 与 [saved] 同一条周期校验：不是这一周期的留底，年龄也谈不上是它的。
         */
        fun savedAgeMs(ck: String): Long {
            return try {
                val e = readAll().optJSONObject(symOf(ck)) ?: return -1L
                if (e.optString("tf", "") != tfOf(ck)) return -1L
                val t = e.optLong("t", 0L)
                if (t > 0L) (System.currentTimeMillis() - t).coerceAtLeast(0L) else -1L
            } catch (_: Exception) { -1L }
        }

    }

    // ---------- 1% 价格精度：d = max(0, 2 - floor(log10 v)) ----------
    // 个位价保留必要小数，三位数以上自动取整；所有价格出口统一走这里
    fun quantD(v: Double): Int {
        if (!(v > 0) || !v.isFinite()) return 2
        return Math.max(0, 2 - Math.floor(Math.log10(v)).toInt())
    }

    fun quantPx(v: Double): String =
        String.format(Locale.US, "%.${quantD(v)}f", v)

    // ---------- 美元口径：汇率层（1 USD = X 外币，原生价 → 美元 = ÷X） ----------
    object FX {
        // 必须显式带 Origin（部分网关据此回放 CORS 头）
        const val ORIGIN = "https://gridcalc.app"
        const val TTL = 6 * 60 * 60 * 1000L // 6小时缓存
        private const val PF = "gridcalc_fx_v1"
        private const val PKEY = "gc_fx"

        // 兜底汇率：内存/留底/网络三条来路全空时 rateOf 曾返回 null ⟹ 整批 K 线不折算、不出图。
        // 改为读时派生：只在真值缺失时生效，不写进 rates、不落盘，屏上标「非实时」；真实汇率一到立刻改用真值，不需要撤销时序。
        // 口径与 rateOf 一致：1 USD = rate X（写成「1 外币 = rate USD」会把价格乘错数量级）。
        // 兜底值取自主源同一接口（KRW 1336.79，备源交叉差 <0.3%）、CNY=6.6672、HKD=7.8467。
        //   `rateOf` 下一次读就直接改用真值 —— 不需要任何「撤销标记」的时序配合。
        private val FALLBACK = mapOf("KRW" to 1336.79, "CNY" to 6.6672, "HKD" to 7.8467)

        /** KRW 兜底日期；CNY/HKD 见 FALLBACK_DATE_BY_CURRENCY。 */
        const val FALLBACK_DATE = "2026-10-14"
        private val FALLBACK_DATE_BY_CURRENCY = mapOf(
            "KRW" to FALLBACK_DATE, "CNY" to "2026-11-18", "HKD" to "2026-11-18"
        )
        private fun fallbackDate(cur: String): String = FALLBACK_DATE_BY_CURRENCY[cur] ?: FALLBACK_DATE

        @Volatile var rates = HashMap<String, Double>()
        @Volatile var dateStr = ""
        @Volatile var ts = 0L
        @Volatile var loaded = false
        @Volatile var inflight = false
        // 汇率异步到达回调（主线程重画说明行+图表）；由 MainActivity 接线。
        var onReady: (() -> Unit)? = null

        // 币种跟随市场分类；无前缀六位数字仍按 KRW（韩国）。
        fun curOf(sym: String): String = when (symType(sym)) {
            "kr" -> "KRW"
            "ashare" -> "CNY"
            "hk" -> "HKD"
            else -> "USD"
        }

        /** 内存/留底里的真实汇率（1 USD = X 外币）；三条来路全空时为 null，不含兜底。 */
        private fun liveRate(cur: String): Double? {
            if (cur == "USD") return 1.0
            val v = rates[cur]
            return if (v != null && v > 0) v else null
        }

        /** 折算用汇率：真值优先，缺失时落到 [FALLBACK]（读时派生，rates 里始终只有真值）。 */
        fun rateOf(cur: String): Double? = liveRate(cur) ?: FALLBACK[cur]

        /** 该币种当前的值是否来自兜底汇率（屏上据此标「非实时」）。 */
        fun isFallback(cur: String): Boolean = cur != "USD" && liveRate(cur) == null

        // 汇率断供时用旧汇率照折 + 行尾注明（不藏行、不静默）；staleness 与 ensure() 的 TTL 同一判据。
        //   （兜底那一档不在这里判：`loaded=false` 时它恒 false，判了也判不出来 —— 见 staleNote。）
        fun rateStale(): Boolean = loaded && (System.currentTimeMillis() - ts >= TTL)
        /** 判据按该品种自己的币种走：现役 KRW/CNY/HKD 都走汇率，所以韩股、A 股、港股都可能标「兜底」。 */
        fun staleNote(cur: String): String = when {
            isFallback(cur) -> "（兜底汇率 ${fallbackDate(cur)}，非实时）"
            rateStale() -> "（旧汇率 $dateStr）"
            else -> ""
        }

        // 缓存键尾缀：美元=1，无汇率=0，有汇率用去尾零十进制串（7.844/1355.05）
        fun keyRate(sym: String): String {
            val r = rateOf(curOf(sym)) ?: 0.0
            if (!(r > 0)) return "0"
            return java.math.BigDecimal(r).stripTrailingZeros().toPlainString()
        }

        private fun pref(c: android.content.Context): android.content.SharedPreferences? =
            try {
                c.getSharedPreferences(PF, android.content.Context.MODE_PRIVATE)
            } catch (_: Exception) {
                null // 写失败降级为内存态,不崩
            }

        // 只在 App 打开/回前台时调一次：缓存新鲜则不动网，过期/缺失才发一次请求（无轮询、无定时器）。
        fun ensure(c: android.content.Context) {
            try {
                if (!loaded) {
                    val s = pref(c)?.getString(PKEY, null)
                    if (!s.isNullOrEmpty()) {
                        val j = JSONObject(s)
                        val m = HashMap<String, Double>()
                        for (k in listOf("KRW", "CNY", "HKD")) {
                            val v = j.optDouble(k, 0.0)
                            if (v > 0) m[k] = v
                        }
                        if (m.isNotEmpty()) {
                            rates = m
                            dateStr = j.optString("date", "")
                            ts = j.optLong("ts", 0L)
                            loaded = true
                        }
                    }
                }
            } catch (_: Exception) {
            }
            // 这里不需要「先补兜底」：兜底是 rateOf 的读时派生，无论本函数何时被调、K 线是否抢在汇率前面，fxify 都拿不到 null。
            //     派生写法没有那个时序可错。）
            if (loaded && rates.keys.containsAll(FALLBACK.keys) && System.currentTimeMillis() - ts < TTL) return
            if (inflight) return
            inflight = true
            Thread {
                try {
                    val (m, d) = fetch()
                    if (m.isNotEmpty()) {
                        // 合并而不是整体替换：源只回部分币种时，整体替换会把另一币种的真值换成兜底（真值再旧也比兜底准）。
                        //   把「上次拉到的真值」换成兜底值（真值再旧也比兜底准）。
                        val merged = HashMap(rates)
                        merged.putAll(m)
                        rates = merged
                        if (d.isNotEmpty()) dateStr = d
                        ts = System.currentTimeMillis()
                        loaded = true
                        try {
                            val o = JSONObject()
                            for ((k, v) in m) o.put(k, v)
                            o.put("date", dateStr)
                            o.put("ts", ts)
                            pref(c)?.edit()?.putString(PKEY, o.toString())?.apply()
                        } catch (_: Exception) {
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    inflight = false
                    // 无论成败都回调：成功→按新汇率重画；失败→说明行切到「暂时没取到/沿用旧缓存」
                    onReady?.invoke()
                }
            }.start()
        }

        private fun parse(s: String, date: String): Pair<Map<String, Double>, String> {
            val j = JSONObject(s)
            val rr = j.optJSONObject("rates") ?: return Pair(emptyMap(), "")
            val m = mutableMapOf<String, Double>()
            for (k in listOf("KRW", "CNY", "HKD")) {
                val v = rr.optDouble(k, 0.0)
                if (v > 0) m[k] = v
            }
            val dt = date.ifEmpty { j.optString("date", "") }
            return if (m.isNotEmpty()) Pair(m, dt) else Pair(emptyMap(), "")
        }

        private fun fetch(): Pair<Map<String, Double>, String> {
            // 主源：frankfurter（ECB 数据）
            try {
                val r = parse(
                    get("https://api.frankfurter.app/latest?from=USD&to=KRW,CNY,HKD",
                        "application/json", UA, 6000, ORIGIN), "")
                if (r.first.isNotEmpty()) return r
            } catch (_: Exception) {
            }
            // 备源：open.er-api
            try {
                val s = get("https://open.er-api.com/v6/latest/USD",
                    "application/json", UA, 6000, ORIGIN)
                val j = JSONObject(s)
                val d = try {
                    val raw = j.optString("time_last_update_utc", "")
                    java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(
                        java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
                            .parse(raw) ?: java.util.Date())
                } catch (_: Exception) {
                    ""
                }
                val r = parse(s, d)
                if (r.first.isNotEmpty()) return r
            } catch (_: Exception) {
            }
            return Pair(emptyMap(), "")
        }

        // 拿不到汇率就明确失败，绝不静默放行未折算值：true = 已折算或本来就是美元，false = 调用方必须走「无源」。
        // false 只留给兜底表里没有的币种（现役 KRW/CNY/HKD 都有兜底）；这条分支守的是量纲不能错，别删。
        fun fxify(vs: List<VendorKs>, sym: String): Boolean {
            val cur = curOf(sym)
            if (cur == "USD") return true            // 本来就是美元，无需折算
            val r = rateOf(cur)
            if (r == null || !(r > 0)) {
                // 没有汇率 ⟹ 明确告诉调用方失败，不折也不假装成功
                return false
            }
            for (vk in vs) {
                if (vk.k.all { it.usd }) continue
                vk.k = vk.k.map { k ->
                    if (k.usd) k
                    else k.copy(
                        o = k.o / r, h = k.h / r, l = k.l / r, c = k.c / r, usd = true)
                }
            }
            return true
        }
    }

    // 终画选优：BN 源 ≥3 根即钉死，否则按 qv 成交额选优

    /** 原样透传（不复权）：按 t 排序后 takeLast(240)；用户裁定不做任何自动复权判定。 */
    fun aggregate(vs: List<VendorKs>): Agg {
        val win = vs.find { it.v == PIN && it.k.size >= 3 }
            ?: vs.maxByOrNull { v -> v.k.sumOf { numD(it.qv) } }!!

        val sorted = win.k.sortedBy { it.t }
        return Agg(sorted.takeLast(240), vendorName(win.v))
    }

    // 手动拆股 / 前复权已整块移除（UI 下线、无读写方）：屏上一律是源给的原始价。

    /** 取不到汇率时抛出（调用方据此给出「汇率未取到」的可见提示）。 */
    class FxMissing : Exception("fx missing")

    /** 只读：取该品种已落地的 K 线，绝不发请求；没有则返回空表（调用方显示「待刷新/无源」，不许自己补抓）。 */
    fun readOnly(sym: String, tf: String): List<VendorKs> {
        val s0 = canonicalSym(sym)
        if (s0.isEmpty()) return emptyList()
        val ck = MktCache.key(fetchKeyOf(s0), tf, FETCH_N)
        MktCache.get(ck)?.let { if (it.isNotEmpty()) return it }
        return runCatching { MktSave.saved(ck) }.getOrNull() ?: emptyList()
    }

    private val acquires =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<List<VendorKs>>>()

    // 在飞登记：按 取数键|周期|live 记「谁在取」，只如实报不改去重语义；行情页据此不再开第二口。
    private val inflightBySym = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 这个 品种+周期（+live 口径）此刻有没有正在取？供调用方判「要不要再开一口」。 */
    fun inFlightFor(sym: String, tf: String, wantLive: Boolean = true): Boolean {
        val s0 = canonicalSym(sym)
        if (s0.isEmpty()) return false
        return inflightBySym.contains(fetchKeyOf(s0) + "|" + tf + "|live=" + wantLive)
    }

    /**
     * 全 App 唯一的 K 线取数口：取数、折算、内存缓存、落盘留底只在这里发生一次，两页只消费返回值。
     *
     * @param refresh true = 跳过内存/落盘复用直接打源；false = 先内存缓存、再落盘，都没有才打源。
     * @throws FxMissing 汇率取不到（调用方据此给出可见提示）。
     */
    fun acquire(
        sym: String, tf: String, refresh: Boolean,
        wantLive: Boolean = false,
        stillCurrent: () -> Boolean = { true },
        requestId: String = ""
    ): List<VendorKs> {
        val s0 = canonicalSym(sym)
        if (s0.isEmpty()) return emptyList()
        val ty = symType(s0)
        // 不支持的代码格式在查缓存之前就拒掉，别把旧数据当现价；A/H 走 CNY/HKD 折算 + 腾讯腿。
        if (ty == "unsupported") throw Exception(unsupportedText(s0))
        // 取数符号与行情页同源（贵金属 GC=F/SI=F），留底键随之统一。
        val fs = fetchKeyOf(s0)
        val ck = MktCache.key(fs, tf, FETCH_N)
        if (!refresh) {
            MktCache.get(ck)?.let { if (it.isNotEmpty()) return it }
            runCatching { MktSave.saved(ck) }.getOrNull()?.let { if (it.isNotEmpty()) return it }
        }
        // 去重键 = 符号|周期|live=wantLive|req=requestId：同键并发只打一次；live 口径不同不合并。
        val ik = fs + "|" + tf + "|live=" + wantLive + "|req=" + requestId
        val mine = java.util.concurrent.CompletableFuture<List<VendorKs>>()
        val prev = acquires.putIfAbsent(ik, mine)
        if (prev != null) {
            return try {
                prev.get(60_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                emptyList()
            }
        }
            // 在飞登记只记本体这一口：合流者等的就是本体。
        val symKey = fs + "|" + tf + "|live=" + wantLive
        inflightBySym.add(symKey)
        try {
            // 可观测信号：缓存命中路径不打这行，同品种第二次进入应为 0 条。
            android.util.Log.i("MktFeed", "K线真取数 $s0 tf=$tf req=$requestId")
            val vs = when (ty) {
                "crypto" -> cryptoLegs(s0).mapNotNull { v ->
                    runCatching { fetchCryptoLeg(v, s0, tf, FETCH_N) }.getOrNull()
                }
                "gold", "silver", "cmdty" -> fetchMetals(fs, tf, FETCH_N)
                else -> fetchStocks(s0, tf, FETCH_N, wantLive = wantLive, stillCurrent = stillCurrent)
            }
            if (vs.isEmpty()) {
                mine.complete(emptyList())
                return emptyList()
            }
            // 折算失败既不缓存、不落盘，也不返回给调用方（未折算的值绝不能往下走）。
            if (!FX.fxify(vs, s0)) throw FxMissing()
            MktCache.put(ck, vs)
            MktSave.store(ck, vs)
            mine.complete(vs)
            return vs
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            inflightBySym.remove(symKey)
            acquires.remove(ik, mine)
        }
    }

    fun profileOf(ksRaw: List<KLine>): Profile {
        // 脏柱过滤：各腿只拦 h<=0，l<=0 的脏行会漏 ⟹ lo 被拉负 ⟹ 支撑算出负值、距支撑 >100%。
        val clean = ksRaw.filter { k ->
            k.o.isFinite() && k.h.isFinite() && k.l.isFinite() && k.c.isFinite() &&
                k.o > 0 && k.h > 0 && k.l > 0 && k.c > 0 && k.h >= k.l
        }
        if (clean.size < 3) {
            // 退化分支（不足 3 根）也必须交回 clean 及其 lo/hi：量程与绘制集合同源，否则脏柱把柱子打出绘图区。
            //   ⟹ 现在把 clean 连同**由它算出的** lo/hi 一起交出去，同源在两条出口上都成立。
            var lo0 = Double.POSITIVE_INFINITY
            var hi0 = Double.NEGATIVE_INFINITY
            clean.forEach { c -> lo0 = min(lo0, c.l); hi0 = max(hi0, c.h) }
            val has = clean.isNotEmpty()
            return Profile(DoubleArray(24), DoubleArray(24), DoubleArray(24),
                if (has) lo0 else 0.0, if (has) hi0 else 1.0,
                0.0, 0.0, 0.0, emptyList(), emptyList(), emptyList(), clean)
        }
        // 尺度带过滤已删除（用户裁定：删、不加任何自动判定），只剩脏柱过滤，20 根合法 K 线一根都不剔。
        // 勿改回按绝对价格判拆股、也别加跳变检测：那等于自己判定拆股，已被否；代价是未填拆股表时支撑可能落在拆股前价位（用户接受）。
        // 下面 val ks 是全项目唯一的「上屏集合」：lo/hi、rv/ru/rd、sup 都由它算，绘制层不复制过滤。
        val ks = clean
        val rows = 24
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        ks.forEach { c ->
            lo = min(lo, c.l)
            hi = max(hi, c.h)
        }
        val w = (hi - lo) / rows
        val ww = if (w == 0.0) 1.0 else w
        val rv = DoubleArray(rows); val ru = DoubleArray(rows); val rd = DoubleArray(rows)
        fun add(s0: Double, s1: Double, vol: Double, up: Boolean) {
            if (!(vol > 0) || !(s1 > s0)) return
            val a = max(0, floor((s0 - lo) / ww).toInt())
            val b = min(rows - 1, floor((s1 - lo) / ww).toInt())
            for (i in a..b) {
                val rl = lo + ww * i
                val rh = lo + ww * (i + 1)
                val ov = max(0.0, min(rh, s1) - max(rl, s0))
                if (ov > 0) {
                    val q = vol * ov / (s1 - s0)
                    rv[i] += q
                    if (up) ru[i] += q else rd[i] += q
                }
            }
        }
        ks.forEach { c ->
            val bTop = max(c.o, c.c)
            val bBot = min(c.o, c.c)
            val grn = c.c >= c.o
            val tw = c.h - bTop
            val bw = bBot - c.l
            val bd = bTop - bBot
            val den = 2 * tw + 2 * bw + bd
            if (!(den > 0)) return@forEach
            add(bBot, bTop, bd * c.v / den, grn)
            val twv = 2 * tw * c.v / den
            val bwv = 2 * bw * c.v / den
            add(bTop, c.h, twv / 2, true)
            add(bTop, c.h, twv / 2, false)
            add(c.l, bBot, bwv / 2, true)
            add(c.l, bBot, bwv / 2, false)
        }
        var poc = 0
        for (i in rv.indices) if (rv[i] > rv[poc]) poc = i
        var up = poc
        var dn = poc
        var sum = rv[poc]
        val t70 = rv.sum() * 0.7
        var g = 0
        while (sum < t70 && g++ < 200) {
            val vu = if (up + 1 < rows) rv[up + 1] else -1.0
            val vd = if (dn - 1 >= 0) rv[dn - 1] else -1.0
            if (vu < 0 && vd < 0) break
            if (vu >= vd) sum += rv[++up] else sum += rv[--dn]
        }
        // 支撑扫描：从高价行往低价行，行量相对运行最高腰斩即第一支撑；后继沿抛弃旧峰，峰下腰斩为下一支撑。
        // 死路续扫：峰下无腰斩不终止整条链，继续下行找更深的峰。
        val supRows = mutableListOf<Int>()
        val supBreakRows = mutableListOf<Int>()

        // 腰斩点之后的支撑落点：往低价方向走，碰到明显回升（>10%）即停，停住前最低那档为支撑。
        // 10% 是分档噪声阈值（24 档量能按 OHLC 摊出，同段 ±10% 抖动不算有序性被打破）。
        val valleyRiseTol = 1.10
        fun snapToValley(row: Int): Int {
            if (row <= 0) return row
            var valley = row
            for (i in row - 1 downTo 0) {
                if (rv[i] > rv[valley] * valleyRiseTol) break
                if (rv[i] < rv[valley]) valley = i
            }
            return valley
        }
        var smax = -1.0
        var b = -1
        for (i in rows - 1 downTo 0) {
            if (rv[i] > smax) smax = rv[i]
            else if (smax > 0 && rv[i] <= smax * 0.5) {
                b = i
                break
            }
        }
        // 命中腰斩后沿递减段走到最低档（小幅回升不算打破递减）；破位门槛仍用半量行。
        var breakRow = b
        if (b >= 0) b = snapToValley(b)
        var gi = 0
        while (b >= 0 && gi++ < rows) {
            supRows.add(b)
            supBreakRows.add(breakRow)
            var m2row = -1
            var climbed = false
            var prev = rv[b]
            var nxt = -1
            for (i in b - 1 downTo 0) {
                // 从上一支撑向低价档扫描，出现至少一档严格上升即为局部峰。
                val prevVol = prev
                if (rv[i] > prevVol) climbed = true
                prev = rv[i]
                if (climbed && rv[i] < prevVol) {
                    // 峰 = 这段爬升的第一个局部高点（上一行 prevVol），不是继续下行遇到的更高量柱。
                    // 取全域最高会把峰抬到底部量墙、第二支撑画错档；也不设量级门槛（曾试，被否）。
                    //   拦掉）；这里改的是**次序**，不设量级门槛。
                    val peakRow = i + 1
                    val peakVol = prevVol
                    for (j in peakRow - 1 downTo 0) {
                        if (rv[j] <= peakVol * 0.5) {
                            nxt = j
                            m2row = peakRow
                            break
                        }
                    }
                    if (nxt >= 0) break   // 峰下腰斩命中 → 第二(三…)支撑
                    // 空手而归不 break：继续下行找更深的峰（死路续扫）
                }
            }
            if (m2row < 0) break
            // Keep the crossing row for eligibility; keep the snapped valley as the line position.
            breakRow = nxt
            b = snapToValley(nxt)
        }
        // sup 是图与距离/联动共用的唯一生产者：沿用高→低发现顺序，只暴露最近 3 条。
        // 支撑价 = 命中档位下沿 lo + ww*it（不是档位中点）：线与高亮柱下沿、支撑块数字三处同值。
        // 上限 3 给开态「跳过第一支撑」留余量；选择规则归 SupSkip，本函数只出线位与破位门槛。
        val supIdx = supRows.take(3)
        val sup = supIdx.map { lo + ww * it }
        // 无 UI/联动消费方：只有 MktProfileTest 断言这三条，别往新代码里引。
        val supBreakIdx = supBreakRows.take(3)
        val supBreakAt = supBreakIdx.map { lo + ww * it }
        val supSegUpper = supBreakIdx.map { lo + ww * (it + 1) }
        return Profile(rv, ru, rd, lo, hi,
            lo + ww * (poc + 0.5), lo + ww * (up + 1), lo + ww * dn,
            sup, supIdx, supBreakAt, ks,
            supSegUpper = supSegUpper, supBreakIdx = supBreakIdx)
    }

    // ---------- 格式化(照搬稿子) ----------

    fun mkFmt(v: Double?): String {
        if (v == null || v.isNaN()) return "--"
        val a = abs(v)
        return when {
            a >= 1000 -> "%,.2f".format(v)
            a >= 1 -> "%.2f".format(v)
            else -> "%.4f".format(v)
        }
    }

    fun mkVol(v: Double?): String {
        if (v == null || v.isNaN()) return "--"
        val a = abs(v)
        return when {
            a >= 1e9 -> "%.2fB".format(v / 1e9)
            a >= 1e6 -> "%.2fM".format(v / 1e6)
            a >= 1e3 -> "%.2fK".format(v / 1e3)
            else -> "%.2f".format(v)
        }
    }

    private fun cal(t: Long): Calendar =
        Calendar.getInstance().apply { timeInMillis = t }

    fun fmtDT(t: Long): String {
        val d = cal(t)
        return "${d.get(Calendar.YEAR)}-${d.get(Calendar.MONTH) + 1}-${d.get(Calendar.DAY_OF_MONTH)}"
    }

    fun fmtMD(t: Long): String {
        val d = cal(t)
        return "${d.get(Calendar.MONTH) + 1}-${d.get(Calendar.DAY_OF_MONTH)}"
    }

    /** 带年份的「YY-M」：只在同一条轴出现重复刻度时用，单年序列仍用 fmtMD。 */
    fun fmtYM(t: Long): String {
        val d = cal(t)
        return "%02d-%d".format(d.get(Calendar.YEAR) % 100, d.get(Calendar.MONTH) + 1)
    }
}
