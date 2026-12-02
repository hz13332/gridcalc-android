package cn.gridcalc.gridcalc

import android.view.View
import app.cash.paparazzi.Paparazzi
import org.junit.Rule
import org.junit.Test

/**
 * 闸 2 浅色基线：elev_1/2/3 有真阴影，最容易在「圆角 + 抬升」处漂。
 * 只渲 XML 静态布局（运行期数据、状态栏/导航栏都不出现）⟹ 数据态归闸 3。
 */
class ScreenshotLightTest {
    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = ShotDevice.config,
        theme = "Theme.GridCalc.Light",
        showSystemUi = false,
        maxPercentDifference = 0.1,
    )

    @Test fun main() = paparazzi.snapshot(paparazzi.inflate<View>(R.layout.activity_main))
    @Test fun fav() = paparazzi.snapshot(paparazzi.inflate<View>(R.layout.page_fav))
    @Test fun market() = paparazzi.snapshot(paparazzi.inflate<View>(R.layout.page_mkt))
    // 计算页稿屏整屏退役后，本基线改看计算 Tab 的根页（layout/page_seg）。
    @Test fun calc() = paparazzi.snapshot(paparazzi.inflate<View>(R.layout.page_seg))
    @Test fun settings() = paparazzi.snapshot(paparazzi.inflate<View>(R.layout.page_settings))
}
