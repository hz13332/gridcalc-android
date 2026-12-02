package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 搜索层单源：内置目录 + Nasdaq slookup（美股）+ 币安 exchangeInfo（加密），美股与加密二选一、不并联、无兜底。
 * 美股分支只认 us_dir.tsv 内的代码（[MktSuggest.usDirHas]）：ETF 与优先股不在目录里，必须被挡。
 */
class MktSuggestTest {

    @Before
    fun loadAsset() {
        assertTrue(TestAssets.loadAll())
    }

    @Test
    fun parsesNasdaqLookupRowsDefensively() {
        // 解析层只做形状清洗（asset 类别、重复、非法符号），业务准入在 [MktSuggest.mergeNasdaqHits]。
        val payload = """
            {"data":[
              {"symbol":"AAPL","name":"Apple Inc. Common Stock","asset":"STOCKS","exchange":"NASDAQ-GS"},
              {"symbol":"aapl","name":"Apple duplicate","asset":"STOCKS","exchange":"NASDAQ-GS"},
              {"symbol":"MSFT","name":"Microsoft Corporation","asset":"STOCKS","exchange":"NASDAQ-GS"},
              {"symbol":"SPY","name":"SPDR S&P 500 ETF Trust","asset":"ETF","exchange":"NYSE ARCA"},
              {"symbol":"^TNX","name":"CBOE 10-Year Treasury","asset":"INDEX","exchange":"INDEX"},
              {"symbol":"","name":"missing","asset":"STOCKS","exchange":"NASDAQ-GS"},
              {"symbol":"BAD SYMBOL","name":"illegal","asset":"STOCKS","exchange":"NASDAQ-GS"}
            ]}
        """.trimIndent()

        val rows = MktSuggest.parseNasdaqLookup(payload)
        assertEquals(listOf("AAPL", "MSFT", "SPY"), rows.map { it.symbol })
        assertEquals("Apple Inc. Common Stock", rows[0].name)
    }

    @Test
    fun parsesBinanceExchangeInfoAsSpotPairsOnly() {
        val payload = """
            {"symbols":[
              {"symbol":"BTCUSDT","baseAsset":"BTC","quoteAsset":"USDT","status":"TRADING"},
              {"symbol":"BTCUSDC","baseAsset":"BTC","quoteAsset":"USDC","status":"TRADING"},
              {"symbol":"ETHUSDT","baseAsset":"ETH","quoteAsset":"USDT","status":"TRADING"},
              {"symbol":"ETHBTC","baseAsset":"ETH","quoteAsset":"BTC","status":"TRADING"},
              {"symbol":"SOLUSDT","baseAsset":"SOL","quoteAsset":"USDT","status":"BREAK"},
              {"symbol":"ADAUSD","baseAsset":"ADA","quoteAsset":"USD","status":"TRADING"}
            ]}
        """.trimIndent()

        // 只收 TRADING + USDT/USDC/USD 报价；BTC 打头只留 BTCUSDT（既有收敛口径）。
        assertEquals(listOf("BTCUSDT", "ETHUSDT", "ADAUSD"), MktSuggest.parseBinanceSymbols(payload))
    }

    @Test
    fun localSearchIsOfflineDirectoryOnly() {
        // 本地即时结果 = 内置目录，不联网就能出。
        val hits = MktSuggest.local("希捷")
        assertTrue("希捷 未命中 STX: $hits", hits.any { it.s == "STX" })
        assertEquals("希捷科技", MktSuggest.favName("STX"))
        assertEquals("西部数据", MktSuggest.favName("wdc"))
    }

    @Test
    fun tencentMarketsRouteThroughTencentDirectory() {
        assertEquals("hk", MktData.symType("00700"))
        assertEquals("ashare", MktData.symType("sh688825"))
        assertEquals("kr", MktData.symType("000660"))
        assertEquals(MktSuggest.RemoteTarget.TENCENT, MktSuggest.remoteTarget("00700"))
        assertEquals(MktSuggest.RemoteTarget.TENCENT, MktSuggest.remoteTarget("sh688825"))
        assertEquals(MktSuggest.RemoteTarget.NONE, MktSuggest.remoteTarget("600000"))
        assertEquals(MktSuggest.RemoteTarget.NONE, MktSuggest.remoteTarget("000660"))
        assertTrue(MktSuggest.favLocal("00700").isEmpty())
        assertTrue(MktSuggest.favLocal("688").isEmpty())
        assertTrue(MktSuggest.favLocal("sh688825").isEmpty())
    }

    @Test
    fun parsesTencentDirectoryNamesAndReplacesLocalMarketPlaceholder() {
        val payload = "v_hint=\"hk~00700~腾讯控股~txkg~GP^sz~000001~平安银行~payh~GP-A\""
        val entries = MktSuggest.parseTencentLookup(payload)
        assertEquals(listOf("00700", "SZ000001"), entries.map { it.symbol })
        assertEquals("腾讯控股", entries.first().name)
        val named = MktSuggest.mergeTencentHits(entries, "00700")
        val merged = MktSuggest.mergeCandidates(
            listOf(SugItem("00700", "港股", true)), named
        )
        assertEquals(1, merged.size)
        assertEquals("腾讯控股", merged.single().tag)
        assertEquals("腾讯控股", MktSuggest.favName("00700"))
        assertEquals("平安银行", MktSuggest.mergeTencentHits(entries, "SZ000001").single().tag)
    }

    @Test
    fun usDirectoryIsTheOnlyAdmissionGate() {
        // 目录内的普通股：放行。
        for (t in listOf("AAPL", "MSFT", "NVDA", "IBM", "DELL")) {
            assertTrue("目录内代码被误挡: $t", MktSuggest.usDirHas(t))
        }
        // 目录外：ETF（SPY/TLT/QQQ）与优先股（JPM.PRC/.PRA）一律不放行。
        for (t in listOf("SPY", "TLT", "QQQ", "JPM.PRC", "JPM.PRA")) {
            assertFalse("目录外代码未被挡: $t", MktSuggest.usDirHas(t))
        }
    }

    @Test
    fun remoteEtfAndPreferredHitsAreDroppedBeforeMerging() {
        // 模拟真实回包：正股与 ETF/优先股混在一起。
        val entries = listOf(
            NasdaqSymbol("AAPL", "Apple Inc. Common Stock"),
            NasdaqSymbol("SPY", "SPDR S&P 500 ETF Trust"),
            NasdaqSymbol("MSFT", "Microsoft Corporation"),
            NasdaqSymbol("TLT", "iShares 20+ Year Treasury Bond ETF"),
            NasdaqSymbol("QQQ", "Invesco QQQ Trust, Series 1"),
            NasdaqSymbol("JPM.PRC", "J P Morgan Chase & Co"),
            NasdaqSymbol("NVDA", "NVIDIA Corporation")
        )
        // ETF 负例：按代码搜，一个都不许进候选。
        for (q in listOf("SPY", "TLT", "QQQ", "JPM.PRC")) {
            assertTrue("$q 不该有候选（目录外）", MktSuggest.mergeNasdaqHits(entries, q).isEmpty())
        }
        assertEquals(listOf("AAPL"), MktSuggest.mergeNasdaqHits(entries, "AAPL").map { it.s })
    }

    @Test
    fun rankFavKeepsChineseNameHitsAndRanksCodePrefixFirst() {
        val items = listOf(
            SugItem("STX", "希捷科技", true),
            SugItem("WDC", "西部数据", false),
            SugItem("AAPL", "苹果", false)
        )
        // 中文名命中靠 tag 参与过滤（s 是代码，不 contains 查询词）。
        assertEquals(listOf("STX"), MktSuggest.rankFav(items, "希捷").map { it.s })
        // 代码查询按「精确 > 前缀」排序。
        assertEquals(listOf("WDC"), MktSuggest.rankFav(items, "WDC").map { it.s })
    }

    @Test
    fun rankFavMatchesEnglishNamesCaseInsensitively() {
        // tag 是英文名时要大小写不敏感：大小写敏感会把本地目录命中整条丢掉（误报「无匹配」）。
        val items = listOf(SugItem("AAPL", "Apple Inc. - Common Stock", false))
        assertEquals(listOf("AAPL"), MktSuggest.rankFav(items, "apple").map { it.s })
    }

    @Test
    fun sortTopPrefersCodeHitsAndCapsAtSix() {
        val codes = listOf("AAPL", "MSFT", "NVDA", "TSLA", "AMZN", "META", "GOOGL", "AMD", "NFLX")
        val items = codes.mapIndexed { i, c -> SugItem(c, MktSuggest.favName(c).ifEmpty { "美股" }, i % 2 == 0) }
        val top = MktSuggest.sortTop(items)
        assertEquals(6, top.size)
        assertTrue("pre 命中必须排前面", top.take(3).all { it.pre })
        assertTrue(top.filter { it.pre }.all { MktSuggest.usDirHas(it.s) })
    }

    @Test
    fun usDirHasIgnoresNamesExtraTable() {
        // usDirHas 不得走 UsNames.search（它把 names_extra 也扫进来）：把 SPY 注入 extra，两道闸都必须拒。
        UsNames.loadExtra(sequenceOf("SPY\t标普500ETF"))
        try {
            assertFalse("names_extra 里的代码不是美股目录成员", MktSuggest.usDirHas("SPY"))
            val hits = MktSuggest.mergeNasdaqHits(
                listOf(NasdaqSymbol("SPY", "State Street SPDR S&P 500 ETF Trust")), "SPY"
            )
            assertTrue("注入 names_extra 也不许把 ETF 放进候选", hits.isEmpty())
        } finally {
            // 还原真资产，避免把注入表漏给后面的用例。
            assertTrue(TestAssets.loadNamesExtra())
        }
    }

    @Test
    fun remoteTargetPreservesExistingSourcesAndRoutesOnlyExplicitAH() {
        // A/H 需交易所前缀；裸六位数仍按韩股兼容处理。
        assertEquals(MktSuggest.RemoteTarget.NONE, MktSuggest.remoteTarget("000660"))
        assertEquals(MktSuggest.RemoteTarget.NONE, MktSuggest.remoteTarget("XAUUSD"))
        assertEquals(MktSuggest.RemoteTarget.NONE, MktSuggest.remoteTarget("CL00Y"))
        assertEquals(MktSuggest.RemoteTarget.TENCENT, MktSuggest.remoteTarget("00700"))
        assertEquals(MktSuggest.RemoteTarget.TENCENT, MktSuggest.remoteTarget("SH688825"))
        assertEquals(MktSuggest.RemoteTarget.NONE, MktSuggest.remoteTarget("比特币"))
        assertEquals(MktSuggest.RemoteTarget.NONE, MktSuggest.remoteTarget("苹果"))
        assertEquals(MktSuggest.RemoteTarget.NASDAQ, MktSuggest.remoteTarget("AAPL"))
        assertEquals(MktSuggest.RemoteTarget.NASDAQ, MktSuggest.remoteTarget("apple"))
        assertEquals(MktSuggest.RemoteTarget.BN, MktSuggest.remoteTarget("BTCUSDT"))
    }

    @Test
    fun legacyFavoriteAHTypesAreRestoredFromSymbol() {
        val out = FavStore.canonicalItems(
            listOf(FavItem("00700", "hk"), FavItem("sh688825", "ashare"), FavItem("STX", "stock"))
        )
        assertEquals(3, out.size)
        assertEquals(FavItem("00700", "hk"), out[0])
        assertEquals(FavItem("SH688825", "ashare"), out[1])
        assertEquals(FavItem("STX", "stock"), out[2])
        assertEquals("港股", FavStore.tag("hk"))
        assertEquals("A股", FavStore.tag("ashare"))
        assertEquals("不支持", FavStore.tag("unsupported"))
    }
}
