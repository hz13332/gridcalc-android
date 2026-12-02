package cn.gridcalc.gridcalc

import java.io.File

/**
 * 单测资产装载器（非产品代码）：JVM 无 Context，读磁盘同名资产走产品同一条解析路径；cwd 是 `app/`，缺资产即失败。
 */
internal object TestAssets {

    private val roots = listOf(
        "src/main/res/raw",
        "app/src/main/res/raw",
        "../app/src/main/res/raw",
        "gridcalc-native/app/src/main/res/raw"
    )

    fun assetFile(name: String): File? =
        roots.map { File(it, name) }.firstOrNull { it.isFile }

    /** 重装美股目录（[name] 默认 us_dir.tsv）；每次调用都重装（见下）。 */
    fun loadUsDir(name: String = "us_dir.tsv"): Boolean {
        val f = assetFile(name) ?: return false
        // 每次都重装：UsNames 是单例，用例会往里灌合成样例，不重装会把它漏给下一个测试类。
        UsNames.load(f.readText().lineSequence())
        return UsNames.isLoaded()
    }

    /** 装载非美股中文名表；返回是否装好。同样每次重装。 */
    fun loadNamesExtra(): Boolean {
        val f = assetFile("names_extra.tsv") ?: return false
        UsNames.loadExtra(f.readText().lineSequence())
        return UsNames.hasExtra()
    }

    /** 两份一起装（大多数用例需要）。 */
    fun loadAll(): Boolean = loadUsDir() && loadNamesExtra()
}
