package cn.gridcalc.gridcalc

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

// ---------- 品种联想 · 数据层 ----------
// 一次搜索最多请求一家远端源，绝不并联，也没有兜底链：① 本地零网络（[UsNames] 离线目录）
// ② A/H（显式 SH/SZ/BJ/HK 前缀）→ Tencent smartbox 目录；③ 美股 → Nasdaq `autocomplete/slookup`；④ 加密 → 币安 `exchangeInfo`
// 没有兜底链：本地与远端都没命中就是「无匹配」，不换源拼数；非美股中文名表不增加任何远端请求
// 美股远端召回一律先过目录闸 [usDirHas]（目录是唯一权威）：不另立名单、不按 asset 猜、不给 ETF/优先股开例外

data class SugItem(val s: String, val tag: String, val pre: Boolean)

/** Nasdaq slookup 的一条证券记录（只有代码与名字；交易所不参与取数）。 */
internal data class NasdaqSymbol(val symbol: String, val name: String)

/** Tencent smartbox directory hit for an A-share or Hong Kong stock. */
internal data class TencentSymbol(val symbol: String, val name: String)

object MktSuggest {

    // ---------- ① 本地即时（零网络） ----------

    /** 本地即时结果（零网络）：离线目录命中 + 裸六位数字的韩股代码行；A/H 名称来自 Tencent。 */
    fun local(q: String): List<SugItem> = sortTop(favLocal(q))

    /** A/H queries wait for Tencent's directory result instead of showing a fake market-only row. */
    fun favLocal(q: String): List<SugItem> {
        val query = queryOf(q)
        if (query.isEmpty()) return emptyList()
        val type = MktData.symType(query)
        if (type == "ashare" || type == "hk") return emptyList()
        // 裸六位数字按契约归韩股（A 股必须带 SH/SZ/BJ 前缀），直出一条代码候选，不打远端。
        if (Regex("^\\d{6}$").matches(query)) {
            return listOf(SugItem(query, "韩股", true))
        }
        return UsNames.search(query, 12)
    }

    fun sortTop(items: List<SugItem>): List<SugItem> =
        items.sortedWith(compareByDescending<SugItem> { it.pre }).take(6)

    /** Replace a local code-only placeholder with a remote hit carrying the real name. */
    internal fun mergeCandidates(local: List<SugItem>, remote: List<SugItem>): List<SugItem> {
        val localKeys = local.map { candidateKey(it.s) }.toSet()
        val remoteByKey = remote.associateBy { candidateKey(it.s) }
        return (local.map { remoteByKey[candidateKey(it.s)] ?: it } +
            remote.filter { candidateKey(it.s) !in localKeys })
            .distinctBy { candidateKey(it.s) }
    }

    private const val NAME_PREFS = "gridcalc_tencent_names_v1"
    private const val NAME_PREFIX = "name:"
    private const val NAME_TIME_PREFIX = "time:"
    private const val NAME_MAX = 200
    private const val NAME_TTL_MS = 7L * 24L * 60L * 60L * 1000L
    private const val NAME_RETRY_MS = 30_000L
    private var appContext: Context? = null
    private var namesLoaded = false
    private val nameInFlight = ConcurrentHashMap<String, Boolean>()
    private val nameAttemptAt = ConcurrentHashMap<String, Long>()
    private val nameTimes = ConcurrentHashMap<String, Long>()
    private val nameGeneration = AtomicInteger(0)
    private val nameExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MktNameLookup").apply { isDaemon = true }
    }

    /** Load the small Tencent name cache before either panel paints its first row. */
    fun attach(c: Context) {
        val app = c.applicationContext
        appContext = app
        if (namesLoaded) return
        val sp = app.getSharedPreferences(NAME_PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val repair = sp.edit()
        for ((key, value) in sp.all) {
            if (!key.startsWith(NAME_PREFIX) || value !is String || value.isBlank()) continue
            val cacheKey = key.removePrefix(NAME_PREFIX)
            val timeKey = NAME_TIME_PREFIX + cacheKey
            val savedAt = sp.getLong(timeKey, now)
            if (now - savedAt <= NAME_TTL_MS) {
                tencentNames[cacheKey] = value
                nameTimes[cacheKey] = savedAt
                if (!sp.contains(timeKey)) repair.putLong(timeKey, savedAt)
            } else {
                repair.remove(key).remove(timeKey)
            }
        }
        repair.apply()
        trimNameCache(sp)
        namesLoaded = true
    }

    private fun trimNameCache(sp: android.content.SharedPreferences? = null) {
        if (tencentNames.size <= NAME_MAX) return
        val keep = nameTimes.entries.sortedByDescending { it.value }.take(NAME_MAX)
            .map { it.key }.toSet()
        val editor = sp?.edit()
        for (key in tencentNames.keys.toList()) {
            if (key !in keep) {
                tencentNames.remove(key)
                nameTimes.remove(key)
                editor?.remove(NAME_PREFIX + key)?.remove(NAME_TIME_PREFIX + key)
            }
        }
        editor?.apply()
    }

    /** Invalidate callbacks from a hidden/destroyed panel without stopping the app-wide daemon. */
    fun cancelPendingNameLookups() {
        nameGeneration.incrementAndGet()
        nameInFlight.clear()
    }

    internal fun rememberTencentName(symbol: String, name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        val key = candidateKey(symbol)
        val now = System.currentTimeMillis()
        tencentNames[key] = clean
        nameTimes[key] = now
        appContext?.getSharedPreferences(NAME_PREFS, Context.MODE_PRIVATE)?.let { sp ->
            sp.edit().putString(NAME_PREFIX + key, clean)
                .putLong(NAME_TIME_PREFIX + key, now).apply()
            trimNameCache(sp)
        }
        trimNameCache()
    }

    /** Look up an A/H name for direct input, restored favorites, or a cold-start market page. */
    fun lookupNameAsync(symbol: String, onName: (String) -> Unit = {}) {
        val canonical = MktData.canonicalSym(symbol)
        val type = MktData.symType(canonical)
        if (type != "ashare" && type != "hk") return
        val key = candidateKey(canonical)
        if (favName(canonical).isNotEmpty()) return
        val now = System.currentTimeMillis()
        val attemptedAt = nameAttemptAt[key] ?: 0L
        if (now - attemptedAt < NAME_RETRY_MS) return
        nameAttemptAt[key] = now
        if (nameAttemptAt.size > NAME_MAX * 2) {
            nameAttemptAt.entries.removeIf { it.value < now - NAME_RETRY_MS }
        }
        if (nameInFlight.putIfAbsent(key, true) != null) return
        val generation = nameGeneration.get()
        nameExecutor.execute {
            try {
                tencentSearch(canonical)
                val resolved = favName(canonical)
                if (resolved.isNotEmpty()) {
                    try {
                        Handler(Looper.getMainLooper()).post {
                            if (generation == nameGeneration.get()) onName(resolved)
                        }
                    } catch (_: Throwable) {
                        if (generation == nameGeneration.get()) onName(resolved)
                    }
                }
            } finally {
                nameInFlight.remove(key)
            }
        }
    }

    /** 品种显示名：A/H 优先用 Tencent 缓存，其余用内置离线名表；未命中返回空串由调用方回落显示代码，不用英文法定名顶替代码。 */
    fun favName(s: String): String {
        val canonical = MktData.canonicalSym(s)
        val key = candidateKey(canonical)
        val name = tencentNames[key]
        if (name != null) {
            val savedAt = nameTimes[key] ?: 0L
            if (System.currentTimeMillis() - savedAt <= NAME_TTL_MS) return name
            tencentNames.remove(key)
            nameTimes.remove(key)
            appContext?.getSharedPreferences(NAME_PREFS, Context.MODE_PRIVATE)?.edit()
                ?.remove(NAME_PREFIX + key)?.remove(NAME_TIME_PREFIX + key)?.apply()
        }
        return UsNames.zhOf(canonical)
    }

    private val tencentNames = ConcurrentHashMap<String, String>()

    /** 这两个模式只建一次：每次调用都 new Regex 会重复编译正则，在自选行重绑时成为主线程热点。 */
    private val RE_CN_A_SHARE = Regex("^(SH|SZ|BJ)\\d{6}$")
    private val RE_HK_CODE = Regex("^HK\\d{1,5}$")

    private fun candidateKey(s: String): String {
        val canonical = MktData.canonicalSym(s).uppercase(Locale.US)
        return when {
            canonical.matches(RE_CN_A_SHARE) -> canonical
            canonical.matches(RE_HK_CODE) -> canonical.drop(2).padStart(5, '0')
            else -> canonical
        }
    }

    private fun queryOf(q: String): String = q.trim().uppercase(Locale.US)

    // ---------- ② 远端（美股 / 加密二选一，一次搜索只打一家） ----------

    /** 远端查询：显式 A/H 走 Tencent 目录，美股走 Nasdaq，加密走币安。 */
    fun remote(q: String): List<SugItem> {
        val query = queryOf(q)
        return when (remoteTarget(query)) {
            RemoteTarget.NONE -> emptyList()
            RemoteTarget.TENCENT -> tencentSearch(query)
            RemoteTarget.BN -> cryptoSearch(query)
            RemoteTarget.NASDAQ -> nasdaqSearch(query)
        }
    }

    /** 远端查询目标；判定见 [remoteTarget]（纯函数，无网络无状态，单测直接断言）。 */
    internal enum class RemoteTarget { NONE, TENCENT, NASDAQ, BN }

    /** 这次输入打哪家远端（纯函数，无网络无状态）：加密→币安；A/H（显式 SH/SZ/BJ/HK）→Tencent；其余美股代码/名称→Nasdaq。 */
    // 韩股、贵金属、商品、unsupported、纯非 ASCII（中文）输入 → NONE，绝不白打一次远端
    internal fun remoteTarget(raw: String): RemoteTarget {
        val query = queryOf(raw)
        if (query.isEmpty()) return RemoteTarget.NONE
        return when (MktData.symType(query)) {
            "unsupported" -> RemoteTarget.NONE
            "ashare", "hk" -> RemoteTarget.TENCENT
            // Bare six-digit codes remain Korean by contract; A-shares must carry SH/SZ/BJ.
            "kr" -> RemoteTarget.NONE
            "crypto" -> RemoteTarget.BN
            "gold", "silver", "cmdty" -> RemoteTarget.NONE
            else -> if (query.none { it.code in 0x20..0x7E }) RemoteTarget.NONE
                    else RemoteTarget.NASDAQ
        }
    }

    // ---------- Tencent A/H directory search ----------

    private const val TX_HINT_URL = "https://smartbox.gtimg.cn/s3/?t=all&q="
    private val TX_MARKETS = setOf("SH", "SZ", "BJ", "HK")

    /** Parse Tencent's v_hint rows: market~code~name~alias~kind, separated by ^. */
    internal fun parseTencentLookup(payload: String): List<TencentSymbol> {
        val quoted = payload.substringAfter("v_hint=\"", "").substringBeforeLast("\"")
        if (quoted.isEmpty() || quoted == "N") return emptyList()
        val hint = quoted.replace(Regex("\\\\u([0-9a-fA-F]{4})")) {
            it.groupValues[1].toInt(16).toChar().toString()
        }
        val out = ArrayList<TencentSymbol>()
        val seen = HashSet<String>()
        for (entry in hint.split('^')) {
            val fields = entry.split('~')
            if (fields.size < 5) continue
            val market = fields[0].trim().uppercase(Locale.US)
            if (market !in TX_MARKETS) continue
            val name = fields[2].trim()
            val kind = fields[4].trim().uppercase(Locale.US)
            if (name.isEmpty() || !kind.startsWith("GP")) continue
            val symbol = normalizeTencentHintSymbol(market, fields[1].trim()) ?: continue
            if (seen.add(symbol)) out.add(TencentSymbol(symbol, name))
        }
        return out
    }

    private fun normalizeTencentHintSymbol(market: String, rawCode: String): String? = when (market) {
        "HK" -> rawCode.takeIf { it.matches(Regex("^\\d{1,5}$")) }?.padStart(5, '0')
        "SH", "SZ", "BJ" -> rawCode.takeIf { it.matches(Regex("^\\d{6}$")) }?.let { market + it }
        else -> null
    }

    internal fun mergeTencentHits(entries: List<TencentSymbol>, q: String): List<SugItem> {
        val query = queryOf(q)
        if (query.isEmpty()) return emptyList()
        val queryKey = candidateKey(query)
        val ranked = entries.mapNotNull { entry ->
            val code = candidateKey(entry.symbol)
            val name = entry.name.uppercase(Locale.US)
            val rank = when {
                entry.symbol == query || code == query || code == queryKey || name == query -> 0
                entry.symbol.startsWith(query) || code.startsWith(query) || code.startsWith(queryKey) || name.startsWith(query) -> 1
                entry.symbol.contains(query) || code.contains(query) || code.contains(queryKey) || name.contains(query) -> 2
                else -> return@mapNotNull null
            }
            rememberTencentName(entry.symbol, entry.name)
            Pair(rank, entry)
        }.sortedBy { it.first }
        return ranked.take(12).map { (rank, entry) ->
            SugItem(entry.symbol, entry.name, rank < 2)
        }
    }

    private fun tencentSearch(query: String): List<SugItem> {
        if (query.isEmpty()) return emptyList()
        val lookupQuery = when {
            query.matches(Regex("^(SH|SZ|BJ|HK)\\d{1,6}$")) -> query.drop(2)
            else -> query
        }
        return try {
            val payload = MktData.get(
                TX_HINT_URL + URLEncoder.encode(lookupQuery, "UTF-8"),
                accept = "text/plain", ua = "Mozilla/5.0", timeoutMs = 8_000,
                referer = "https://gu.qq.com/"
            )
            mergeTencentHits(parseTencentLookup(payload), query)
        } catch (e: Exception) {
            android.util.Log.w("MktSymDir", "Tencent A/H lookup failed: " + e)
            emptyList()
        }
    }

    // ---------- Nasdaq 官方按词搜索（美股唯一远端） ----------

    private const val NQ_LOOKUP_URL = "https://api.nasdaq.com/api/autocomplete/slookup/10?search="

    /** Nasdaq 回的是 `^[A-Z][A-Z0-9.\\-]{0,9}$` 形态的代码；非法/重复一律丢。 */
    private val NASDAQ_SYMBOL = Regex("^[A-Z][A-Z0-9.\\-]{0,9}$")

    /** 解析 Nasdaq `autocomplete/slookup` 回包（纯函数）：只要 STOCKS / ETF 两类资产，指数/期权/基金等其它形态不进联想。 */
    internal fun parseNasdaqLookup(payload: String): List<NasdaqSymbol> {
        if (payload.isBlank()) return emptyList()
        return try {
            val rows = JSONObject(payload).optJSONArray("data") ?: return emptyList()
            val out = ArrayList<NasdaqSymbol>(rows.length())
            val seen = HashSet<String>()
            for (i in 0 until rows.length()) {
                val r = rows.optJSONObject(i) ?: continue
                val asset = r.optString("asset", "").uppercase(Locale.US)
                if (asset != "STOCKS" && asset != "ETF") continue
                val code = r.optString("symbol", "").trim().uppercase(Locale.US)
                if (!NASDAQ_SYMBOL.matches(code) || !seen.add(code)) continue
                out.add(NasdaqSymbol(code, r.optString("name", "").trim()))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun nasdaqLookup(query: String): List<NasdaqSymbol> {
        if (query.isEmpty()) return emptyList()
        return try {
            val payload = MktData.get(
                NQ_LOOKUP_URL + java.net.URLEncoder.encode(query, "UTF-8"),
                accept = "application/json", ua = "Mozilla/5.0",
                timeoutMs = 8_000, referer = "https://www.nasdaq.com/"
            )
            parseNasdaqLookup(payload)
        } catch (e: Exception) {
            android.util.Log.w("MktSymDir", "nq lookup failed: " + e)
            emptyList()
        }
    }

    /** 美股远端命中的准入闸：代码必须在内置离线目录（`us_dir.tsv`）里，目录外的一个都不进候选。 */
    // 判据只有「目录里有没有这个代码」（ETF/优先股不在目录 ⟹ 整条挡掉）；刻意不按 `asset` 过滤（不可靠：JPM.PRC 也标 STOCKS），不维护名单、不给 ETF 开例外
    internal fun usDirHas(symbol: String): Boolean = UsNames.hasUs(symbol)

    /** 美股远端命中的合并：目录准入 → 排序 → 显示名（纯函数，不联网）。 */
    internal fun mergeNasdaqHits(entries: List<NasdaqSymbol>, q: String): List<SugItem> {
        val query = q.trim().uppercase(Locale.US)
        if (query.isEmpty()) return emptyList()
        val ranked = entries.mapNotNull { entry ->
            val symbol = entry.symbol
            // ⚠ 准入先于排序：目录外的一律不进候选（ETF/优先股/权证在这里被挡掉）。
            if (!usDirHas(symbol)) return@mapNotNull null
            val name = entry.name.uppercase(Locale.US)
            val rank = when {
                symbol == query || name == query -> 0
                symbol.startsWith(query) || name.startsWith(query) -> 1
                symbol.contains(query) || name.contains(query) -> 2
                else -> return@mapNotNull null
            }
            Pair(rank, entry)
        }.sortedBy { it.first }
        return ranked.take(8).map { (rank, entry) ->
            val cn = UsNames.zhOf(entry.symbol)
            SugItem(entry.symbol, if (cn.isNotEmpty()) cn else entry.name.ifEmpty { "美股" }, rank < 2)
        }
    }

    /** 美股搜索：Nasdaq 官方按词接口（2.3–2.6KB/次）+ 目录准入（见 [usDirHas]）。 */
    // 显示名取「内置中文名 > Nasdaq 英文名 > 美股」
    internal fun nasdaqSearch(q: String): List<SugItem> {
        val query = queryOf(q)
        if (query.isEmpty()) return emptyList()
        return mergeNasdaqHits(nasdaqLookup(query), query)
    }

    // ---------- 币安 exchangeInfo（加密唯一目录） ----------

    private const val BN_INFO_URL =
        "https://data-api.binance.vision/api/v3/exchangeInfo?permissions=SPOT"
    private const val BN_TTL_MS = 6 * 60 * 60 * 1000L     // 目录 6 小时（币对新上/下架不频繁）
    private const val BN_RETRY_MS = 60 * 1000L            // 失败 1 分钟内不再重试（别猛打）
    private val SPOT_QUOTES = setOf("USDT", "USD", "USDC")

    private val bnLock = Any()
    @Volatile private var bnCache: List<String>? = null
    @Volatile private var bnAt = 0L
    @Volatile private var bnRetryAt = 0L

    /** 解析币安 `exchangeInfo`（纯函数）：只收 `status=TRADING` 且报价币在 [SPOT_QUOTES] 的现货对；BTC 打头只留 BTCUSDT（见 [converged]）。 */
    internal fun parseBinanceSymbols(payload: String): List<String> {
        if (payload.isBlank()) return emptyList()
        return try {
            val arr = JSONObject(payload).optJSONArray("symbols") ?: return emptyList()
            val out = ArrayList<String>(arr.length())
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                if (r.optString("status", "") != "TRADING") continue
                val quote = r.optString("quoteAsset", "").uppercase(Locale.US)
                if (quote !in SPOT_QUOTES) continue
                val base = r.optString("baseAsset", "").uppercase(Locale.US)
                if (base.isEmpty()) continue
                val sym = base + quote
                if (!converged(sym) || !seen.add(sym)) continue
                out.add(sym)
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 全币对目录（懒缓存）。 */
    // 单次 ~1.0MB（exchangeInfo 含每个币对的过滤器定义）：只在币对形态的搜索里取一次；成功缓存 6 小时、失败 1 分钟冷却
    private fun binanceSymbols(): List<String> {
        val now = System.currentTimeMillis()
        bnCache?.let { if (now - bnAt < BN_TTL_MS) return it }
        synchronized(bnLock) {
            bnCache?.let { if (System.currentTimeMillis() - bnAt < BN_TTL_MS) return it }
            if (System.currentTimeMillis() < bnRetryAt) return bnCache ?: emptyList()
            val got = try {
                parseBinanceSymbols(MktData.get(BN_INFO_URL, accept = "application/json",
                    timeoutMs = 15_000))
            } catch (e: Exception) {
                android.util.Log.w("MktSymDir", "binance exchangeInfo failed: " + e)
                emptyList()
            }
            return if (got.isEmpty()) {
                bnRetryAt = System.currentTimeMillis() + BN_RETRY_MS
                bnCache ?: emptyList()
            } else {
                bnCache = got
                bnAt = System.currentTimeMillis()
                bnRetryAt = 0L
                got
            }
        }
    }

    // BTC 收敛口径：BTC 打头只留 BTCUSDT，其余变体一律不收。
    private fun converged(s: String): Boolean =
        !(s.startsWith("BTC") && s != "BTCUSDT")

    private fun cryptoSearch(query: String): List<SugItem> {
        val out = mutableListOf<SugItem>()
        // binanceSymbols 已按 BTC 收敛口径过滤且去重，这里只做前缀匹配与条数截断。
        for (s in binanceSymbols()) {
            if (s.startsWith(query) && out.size < 20) {
                out.add(SugItem(s, "币", true))
            }
        }
        return out
    }

    // ---------- 自选搜索的排序与过滤 ----------

    /** 精确 > 前缀 > 包含，最多 12 条（照稿 `paintFavResults`）。 */
    // 勿按 `it.s !in mine` 过滤：剔掉已收藏项会让稿的三态阶梯结构性不可达（搜已收藏品种得「无匹配」误报）
    // 已收藏项须留在候选里，由行态判定（FavPanel `it.s in mine -> SugState.IN_LIST`）出「已在自选」；`mine` 因此不参与过滤，仅保留签名
    fun rankFav(items: List<SugItem>, q: String): List<SugItem> {
        val query = queryOf(q)
        fun rank(x: SugItem): Int = when {
            x.s == query -> 0
            x.s.startsWith(query) -> 1
            else -> 2
        }
        // 中文名命中的条目 s=代码、tag=中文名（或英文名）⟹ tag 参与过滤，否则 s=STX 配 q=希捷 会被丢
        // 英文名不是全大写（`Apple Inc. - Common Stock`）⟹ 必须大小写不敏感，否则搜 `APPLE` 会把命中的 AAPL 整条丢掉
        return items.filter {
            it.s.contains(query) || query.contains(it.s) ||
                it.tag.uppercase(Locale.US).contains(query)
        }
            .sortedWith(compareBy<SugItem> { rank(it) })
            .take(12)
    }
}
