package cn.gridcalc.gridcalc

import app.cash.paparazzi.DeviceConfig
import com.android.resources.Density

/**
 * 闸 2（Paparazzi 截图回归）的设备口径：渲染密度只认 Density 档位（XXHIGH = 3.0×），不是 xdpi。
 *
 * 真机 2.75× 与 3.0× 差约 9%，登记为残差 R-9 ⟹ Paparazzi 图只看相对变化，不能与真机逐像素比；
 * 逐像素比对的闸是真机 adb 截图 ↔ golden（dpr 2.75）。升级 Paparazzi 要重跑 ScaleProbeTest。
 */
object ShotDevice {
    val config = DeviceConfig(
        screenWidth = 1080,
        screenHeight = 2400,
        xdpi = 440,               // 元数据（真机实际 dpi）；不参与缩放计算
        ydpi = 440,
        density = Density.XXHIGH, // 480dpi = 3.0×（Paparazzi 唯一能给到的近档）
        softButtons = false,
    )
}
