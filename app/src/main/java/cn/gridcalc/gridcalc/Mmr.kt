package cn.gridcalc.gridcalc

/** 维持保证金率阶梯：全 App 唯一一份（网格与分段吸筹共用，否则同杠杆两个爆仓价）。 */
internal val MMR_KNOWN: List<Pair<Double, Double>> = listOf(
    5.0 to 0.10,
    10.0 to 0.05,
    20.0 to 0.025,
    25.0 to 0.02,
    50.0 to 0.01,
    75.0 to 0.0065,
    100.0 to 0.005,
    150.0 to 0.004
)

/** 取上界覆盖 lev 的第一档；越界取端点档。 */
internal fun mmrOf(lev: Double): Double {
    val x = if (lev.isFinite() && lev > 0) lev else 1.0
    val known = MMR_KNOWN
    // 阶梯查表，勿在档位边界之间插值。
    var v = known[0].second
    for ((edge, rate) in known) {
        if (x <= edge) { v = rate; break }
        v = rate
    }
    return v
}
