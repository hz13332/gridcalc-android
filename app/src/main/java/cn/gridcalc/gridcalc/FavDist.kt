package cn.gridcalc.gridcalc

import android.content.Context
import org.json.JSONObject

// 自选距离列：每行 距支撑% + 现价 + 涨跌幅；key=type|SYM|tf|n（tf/n 取 distWin 冻结窗）
// 成功缓存一个刷新周期(MktData.PULL_CYCLE_MS)，失败只压 5 秒让重试环能再拉
// 数据源：币/股走现有 legs；黄金/白银与 17 种商品走东财(fetchMetals：GC=F、SI=F、00Y 尾码)
// 支撑取 SupSkip.shown，全部跌破时回退「现价上方最近一条」
// 距离 = |现价-支撑|/现价×100，恒 ≥ 0；无支撑=软失败(数据已到但算不出支撑)，按成功缓一个刷新周期、不进 5 秒重试
// 跨进程持久化只存派生量(pct/现价/涨跌/时间戳/状态)，不落 K 线；冷启动/断网沿用旧值

data class DistR(
    val ok: Boolean,
    val pct: Double = 0.0,
    val price: Double = 0.0,
    val chg: Double = 0.0,
    val why: String = "—",
    val soft: Boolean = false,
    val ts: Long = 0L
)

object FavDist {
    private const val TTL_OK = MktData.PULL_CYCLE_MS
    private const val TTL_FAIL = 5 * 1000L

    // 勿恢复「·旧值」后缀与 24h 阈值；旧值判据只有 FavPanel.isStale() 的 60s 阈值（仅用于屏底「实时数」计数）

    // SharedPreferences 与记录引擎同介质；只存派生量 pct/px/chg/ts/st，绝不序列化 K 线
    // 上限 MAXE 条按 ts 淘汰最旧；读写异常吞掉，失败降级为「无旧值」，绝不崩溃
    private const val PF = "gridcalc_dist_v1"
    private const val PKEY = "gc_dist"
    private const val MAXE = 200
    private const val MAX_CACHE = 200

    // Access-order keeps frequently reused favorites hot while bounding JVM heap growth.
    private val cache = LinkedHashMap<String, Pair<Long, DistR>>(32, 0.75f, true)

    @Synchronized
    private fun putCache(k: String, value: Pair<Long, DistR>) {
        cache[k] = value
        while (cache.size > MAX_CACHE) {
            cache.remove(cache.entries.iterator().next().key)
        }
    }
    private var app: Context? = null
    private val store = mutableMapOf<String, JSONObject>()
    @Volatile private var loaded = false
    // 本会话已成功过的key(与save同刻写入):后台补抓轮只补未成功行,幂等不再重复请求
    private val okSeen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    // 同 key 在途复用：首个发起者取数（网络请求绝不在锁内做），并发者等它的 Future
    // 勿改回 per-key monitor 包住「取数+落盘」：那样会锁竞争数十秒，违反「不阻塞界面」
    private val inflight =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<DistR>>()
    private val forceInflight =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<DistR>>()
    private val latestToken = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // 在途等待上限:超过即认为首抓者已失联,回落缓存/失败文案,绝不无限期挂住调用线程
    private val inflightWaitMs = 60_000L

    fun attach(c: Context) {
        if (app == null) app = c.applicationContext
        ensureLoaded()
    }

    // 字符串键（照稿 favKey().key）：对象作键会永远 miss
    // 键只在「跳过第一支撑」开态追加 SupSkip.KEY_SUFFIX("|skip1")；关态必须逐字等于 `type|SYM|tf|n`（MktDataAliasTest.kt:41 钉着）
    // 两种模式的缓存/落盘条目并存，来回拨动各自命中；切换靠新键 miss 自然重算，canonicalKey 原样保留第 5 段
    fun key(
        s: String, tf: String, n: Int, skip: Boolean = SupSkip.current(s)
    ): String =
        MktData.symType(s) + "|" + MktData.canonicalSym(s) + "|" + tf + "|" + n +
            SupSkip.keySuffix(skip)

    /** Canonicalize persisted/cache keys while preserving legacy type/tf/n segments. */
    internal fun canonicalKey(raw: String): String {
        val p = raw.split("|")
        if (p.size < 4) return raw
        return p[0] + "|" + MktData.canonicalSym(p[1]) + "|" +
            p.drop(2).joinToString("|")
    }

    @Synchronized
    fun cached(s: String, tf: String, n: Int, skip: Boolean = SupSkip.current(s)): DistR? {
        val h = cache[key(s, tf, n, skip)] ?: return null
        val ttl = if (h.second.ok || h.second.soft) TTL_OK else TTL_FAIL
        if (System.currentTimeMillis() - h.first >= ttl) return null
        return h.second
    }

    // 本会话是否已成功过该key(后台补抓的幂等判据)
    fun doneOk(k: String): Boolean = okSeen.contains(k)

    /** 丢掉某品种的距离缓存（只清内存态），让下一次 [compute] 按最新 K 线重算；不动落盘旧值，按品种清所有 tf/n 键。 */
    @Synchronized
    fun invalidateSymbol(s: String) {
        val u = MktData.canonicalSym(s)
        if (u.isEmpty()) return
        val prefix = MktData.symType(u) + "|" + u + "|"
        cache.keys.removeAll { it.startsWith(prefix) }
    }


    /** 落盘旧值粗防线：负值（支撑算在现价上方）或 >200%（未填拆股表的拆股异常）一律丢弃重算，绝不拿它顶屏。 */
    private fun sane(pct: Double): Boolean = pct.isFinite() && pct >= 0.0 && pct <= 200.0

    // 跨进程持久化旧值(无/坏则null):杀进程重进、断网时兜底展示上次成功值
    fun lastOk(s: String, tf: String, n: Int, skip: Boolean = SupSkip.current(s)): DistR? {
        ensureLoaded()
        val v = synchronized(store) { store[key(s, tf, n, skip)] } ?: return null
        if (v.optString("st") != "ok") return null
        val pct = v.optDouble("pct", Double.NaN)
        if (pct.isNaN()) return null
        if (!sane(pct)) return null          // 旧版坏值：不顶屏，交给重算
        return DistR(true, pct, v.optDouble("px", 0.0), v.optDouble("chg", 0.0),
            ts = v.optLong("ts", 0L))
    }

    // 展示优先级唯一所有者：新值 ok/soft 恒优先；硬失败(无源/超时)才沿用落盘旧值，从未成功过才回落失败文案
    fun display(
        s: String, tf: String, n: Int, fresh: DistR?, skip: Boolean = SupSkip.current(s)
    ): DistR? {
        if (fresh != null && (fresh.ok || fresh.soft)) return fresh
        lastOk(s, tf, n, skip)?.let { return it }
        return fresh
    }

    /** 屏上最终显示的那一行：与 [display] 同源，内含新鲜缓存，调用方不必自己拼。 */
    fun shown(s: String, tf: String, n: Int, skip: Boolean = SupSkip.current(s)): DistR? =
        display(s, tf, n, cached(s, tf, n, skip), skip)


    private fun ensureLoaded() {
        if (loaded) return
        synchronized(store) {
            if (loaded) return
            val a = app ?: return
            try {
                val txt = a.getSharedPreferences(PF, Context.MODE_PRIVATE)
                    .getString(PKEY, "{}") ?: "{}"
                val o = JSONObject(txt)
                val normalized = LinkedHashMap<String, JSONObject>()
                val it = o.keys()
                while (it.hasNext()) {
                    val rawKey = it.next()
                    val entry = o.optJSONObject(rawKey) ?: continue
                    val canonical = canonicalKey(rawKey)
                    // A canonical record wins even when an old alias was serialized first.
                    if (!normalized.containsKey(canonical) || rawKey == canonical) {
                        normalized[canonical] = entry
                    }
                }
                store.clear()
                store.putAll(normalized)
                if (normalized.keys != o.keys().asSequence().toSet()) {
                    val migrated = JSONObject()
                    for ((k, v) in normalized) migrated.put(k, v)
                    a.getSharedPreferences(PF, Context.MODE_PRIVATE)
                        .edit().putString(PKEY, migrated.toString()).apply()
                }
            } catch (_: Exception) {
            }
            loaded = true
        }
    }

    // 成功即落盘(仅派生量);超上限按ts淘汰最旧;任何异常吞掉不崩
    private fun save(k: String, r: DistR) {
        val a = app ?: return
        ensureLoaded()
        val canonical = canonicalKey(k)
        try {
            synchronized(store) {
                store[canonical] = JSONObject()
                    .put("pct", r.pct).put("px", r.price).put("chg", r.chg)
                    .put("ts", r.ts).put("st", "ok")
                while (store.size > MAXE) {
                    var oldest: String? = null
                    var ots = Long.MAX_VALUE
                    for ((kk, v) in store) {
                        val t = v.optLong("ts", 0L)
                        if (t < ots) {
                            ots = t
                            oldest = kk
                        }
                    }
                    val od = oldest ?: break
                    store.remove(od)
                }
                try {
                    val o = JSONObject()
                    for ((kk, v) in store) o.put(kk, v)
                    a.getSharedPreferences(PF, Context.MODE_PRIVATE)
                        .edit().putString(PKEY, o.toString()).apply()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    // 同步从共享数据引擎读取并缓存派生结果（调用方放后台线程）；同 key 的重复计算复用在途结果
    // skip 取当前模式快照：一次 compute 内 key/cached/lastOk/derive/save 全用这一个快照，避免拨动与在途计算交叉时写错键
    fun compute(s: String, tf: String, n: Int, skip: Boolean = SupSkip.current(s)): DistR =
        compute(s, tf, n, false, skip)

    /** 绕过本地派生缓存（一个刷新周期），按共享数据引擎当前批次重算距离；不发网络请求，唯一取数口是 [MktData.acquire]。 */
    // 调用方须先确认 acquire(refresh=true) 返回了新批次，失败时不得用旧留底重算并刷新时间戳
    fun recomputeFresh(s: String, tf: String, n: Int, skip: Boolean = SupSkip.current(s)): DistR =
        compute(s, tf, n, true, skip)

    private fun compute(
        s: String, tf: String, n: Int, forceRecompute: Boolean, skip: Boolean
    ): DistR {
        // 模式快照：本次计算的键/缓存/派生/落盘全程只用这一个值（入口之后不再读全局）。
        val mode = skip
        if (!forceRecompute) cached(s, tf, n, mode)?.let { return it }
        val k = key(s, tf, n, mode)
        if (!forceRecompute) {
            forceInflight[k]?.let { return awaitResult(it, s, tf, n, mode) }
        }
        val mine = java.util.concurrent.CompletableFuture<DistR>()
        if (forceRecompute) {
            val previousForce = forceInflight.putIfAbsent(k, mine)
            if (previousForce != null) return awaitResult(previousForce, s, tf, n, mode)
        }
        val ik = if (forceRecompute) "$k#recompute" else k
        val prev = inflight.putIfAbsent(ik, mine)
        if (prev != null) {
            if (forceRecompute) forceInflight.remove(k, mine)
            return awaitResult(prev, s, tf, n, mode)
        }
        val token = System.nanoTime()
        latestToken[k] = token
        try {
            val r = deriveFromAvailable(s, tf, n, k, forceRecompute, mode, token)
            mine.complete(r)
            return r
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            inflight.remove(ik, mine)
            if (forceRecompute) forceInflight.remove(k, mine)
            latestToken.remove(k, token)
        }
    }

    private fun awaitResult(
        future: java.util.concurrent.CompletableFuture<DistR>,
        s: String, tf: String, n: Int, skip: Boolean
    ): DistR = try {
        future.get(inflightWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    } catch (_: Exception) {
        cached(s, tf, n, skip) ?: DistR(false, why = "—超时")
    }

    /** 只从共享数据引擎读当前批次并派生距离；所有网络取数都由 MktData.acquire 负责。 */
    private fun deriveFromAvailable(
        s: String, tf: String, n: Int, k: String,
        forceRecompute: Boolean = false, skip: Boolean = SupSkip.current(s), token: Long
    ): DistR {
        // 二次守卫：compute 入口（同判 forceRecompute）之后、到这里之前若有别的线程刚填好缓存，这一行命中（极窄竞态）。
        if (!forceRecompute) cached(s, tf, n, skip)?.let { return it }
        // 不支持的代码格式：不读旧 K 线、不算支撑，保留「—不支持」状态
        if (MktData.symType(s) == "unsupported") {
            val bad = DistR(false, why = "—不支持")
            if (latestToken[k] == token) putCache(k, Pair(System.currentTimeMillis(), bad))
            return bad
        }
        val t0 = System.currentTimeMillis()
        var r = DistR(false)
        try {
            // 自选页绝不自己发请求：只读数据引擎已落好的那批(内存缓存→落盘留底)，取数统一由 MktData.acquire 负责 ⟹ 两屏同一批数据
            // forceRecompute 只表示"绕过本文件派生缓存（一个刷新周期）、按当前这批重算"，不再表示"真抓"
            val vs = MktData.readOnly(s, tf)
            if (vs.isNotEmpty()) {
                val ag = MktData.aggregate(vs)
                // 显示侧与取数侧分离后 ag.ks 可能是 240 根；距离按 distWin 的 n 切尾，与行情 renderAgg 同口径。
                val show = ag.ks.takeLast(n.coerceAtLeast(2))
                if (show.size >= 2) {
                    val vp = MktData.profileOf(show)
                    // 现价优先用 [MktData.quoteForDisplay]（最近一次成交），过两道闸：dayOk（最近交易日）与「不早于本批日线」
                    // 闸的锚点取 LastDaily 与「这批图末根」的晚者（冷启动 LastDaily 为空，取 0 会放过旧报价）
                    // 没有报价（A/H/币/商品把盘中价放在日线里）→ 回落本批末根收盘
                    val curQ = MktData.quoteForPrice(
                        MktData.quoteForDisplay(s), MktData.batchAnchor(s, show.last().t)
                    )
                    // 在盘中用盘中报价、收盘用收盘价；口径与行情页同一份（[MktData.currentPriceOf] + [MktData.currentCloseOf]）
                    // 收盘价取「当日日线收盘，没有则本批末根收盘」
                    val cur = MktData.currentPriceOf(
                        curQ,
                        MktData.currentCloseOf(MktData.lastDailyOf(s)?.close, show.last().c)
                    )
                    val prv = show[show.size - 2].c
                    // 支撑选择规则只调 SupSkip（唯一所有者），勿在此自写「现价下方过滤 / 取前两条」的第二份逻辑
                    // B = 线位严格低于现价（还没被跌破），保 S 顺序，F 再按开关取前两条；与行情页 supShow 同源
                    // 两页 cur 是同一个数 ⟹ 破位判定一致；但支撑显示规则本就不同（见下回退口径）
                    val below = SupSkip.below(vp.sup, cur)
                    val shownSup = SupSkip.shown(vp.sup, cur, skip)
                    // 屏上只有一条支撑 ⟹ 取第一条即可（SupSkip.shown 已收敛为 ≤1 条）
                    val sup1 = shownSup.getOrNull(0)
                    // 回退口径：关态或下方支撑为空 → 回退「现价上方最近一条」
                    // 开态且下方支撑非空却被跳空（|B|==1）→ 软失败，绝不回退上方支撑（会把「已跌破」伪装成「距支撑」）
                    val sup = when {
                        sup1 != null -> sup1
                        !skip || below.isEmpty() -> vp.sup.filter { it >= cur }.minOrNull()
                        else -> null
                    }
                    r = if (sup != null && cur > 0) {
                        // 距支撑恒 ≥ 0（「有没有跌破」由图上的价格线表达，不由这个数表达）。
                        DistR(
                            true, Math.abs((cur - sup) / cur * 100.0), cur,
                            // 有报价时用同一份报价自己的涨跌（同源同刻）；否则按本批末两根算。
                            curQ?.pct ?: if (prv > 0) (cur - prv) / prv * 100.0 else 0.0,
                            ts = System.currentTimeMillis()
                        )
                    } else {
                        // 数据拉到、但该窗口算不出支撑（≠「无源」）：软失败，按成功缓存。
                        DistR(false, soft = true, why = "—无支撑")
                    }
                }
            }
        } catch (_: Exception) {
            // 本地派生失败（K 线不足、列缺失等）落到下面的「—无源」，绝不拿半截数据顶屏；本函数零 I/O，9s 判据取不到，真超时只在 awaitResult
        }
        // 仅真失败(数据没到)才标无源/超时;soft按成功走一个刷新周期的缓存、不进5秒重试
        if (!r.ok && !r.soft) r = DistR(
            false,
            why = if (System.currentTimeMillis() - t0 >= 9000) "—超时" else "—无源"
        )
        if (latestToken[k] == token) putCache(k, Pair(System.currentTimeMillis(), r))
        if (r.ok) {
            okSeen.add(k)
            save(k, r)
        }
        return r
    }

    // lightPx:轻量重用派生缓存；过期后只从共享 K 线批次重算，不发网络请求。
    fun lightPx(s: String, tf: String, n: Int, skip: Boolean = SupSkip.current(s)): DistR =
        cached(s, tf, n, skip) ?: compute(s, tf, n, skip)
}
