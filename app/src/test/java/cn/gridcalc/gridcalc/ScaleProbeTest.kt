package cn.gridcalc.gridcalc

import android.view.View
import app.cash.paparazzi.Paparazzi
import org.junit.Rule
import org.junit.Test

/**
 * 口径探针：量 Paparazzi 本次 dp → px 实际比例，须与真机一致（2.75×），否则 golden 不能与真机逐像素比。
 * 量法：100dp 红方块在图中的像素宽 ÷ 100；配套脚本 toolchain/paparazzi/scale_probe.py。
 */
class ScaleProbeTest {
    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = ShotDevice.config,
        theme = "Theme.GridCalc.Light",
        showSystemUi = false,
    )

    @Test fun probe() {
        val dm = paparazzi.context.resources.displayMetrics
        println("[probe] density=${dm.density} widthPx=${dm.widthPixels} heightPx=${dm.heightPixels} scaledDensity=${dm.scaledDensity}")
        paparazzi.snapshot(paparazzi.inflate<View>(R.layout.zz_scale_probe))
    }
}
