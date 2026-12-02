# 网格交易收益计算器 - 安卓原生版

原生 Kotlin + XML 实现,计算逻辑与旧 Kivy 版一致:等比网格,爆仓价=支撑价×(1−步长阈值×3),杠杆强平价另计(副行「强平价」)。

## 功能

- 计算页:7 个参数输入,输完即算;结果 Hero + 2×2 指标;网格明细(买卖徽章/累计净收益/斑马纹)
- 设置页:外观三档(跟随系统/浅色/深色,自动跟手机夜间模式)、手续费率、维持保证金率
- 底部 计算/设置 Tab,离线运行,不联网

## 拿 APK(不用自己装环境)

1. 打开仓库的 Actions 页面,等 Build APK 跑完(约 5-10 分钟)。
2. 在 Artifacts 里下载 GridCalc-apk,或直接去 Releases 按版本号下载(`v2.0` 这种)。
3. 传到手机上点安装即可。签名说明:仓库各版包（含 GitHub Release 的 v5.5）用的是**同一把签名钥匙**
   （证书 SHA-256 `81dd2800737f35b07dd3b57253a7afd3be5694e5a321e2e3f74e8fbd12bc60e0`），
   且 versionCode 逐版递增，所以**直接覆盖安装即可，不用卸载**（卸载会丢掉自选和设置）。
   除非签名对不上（换了钥匙），才需要先卸载旧版 —— 那时先备份自选。

## 自己构建

```bash
# 需要 JDK 17 + Android SDK(platform-33, build-tools)
./gradlew assembleDebug
# 生成的包在 <构建目录>/outputs/apk/debug/app-debug.apk
# 构建目录由根 build.gradle.kts 的 ascii-build 规则决定（中文工程路径下重定向到
# <工作区>/.gc-build-cache/gradle/app）；查 buildDir 用 ./gradlew -q :app:properties
```

## 版本规则

- 版本号唯一来源:`app/build.gradle.kts` 的 `versionName`,Release 名即 `v{versionName}`。
- 小版本(小数点后)自动递增,大版本(小数点前)由维护者指定。

## 默认参数说明

- 手续费率默认 0.05%,维持保证金率默认 100%。
- MMR=100% 时杠杆强平价(路径法)恒等于触发价(加杠杆后保证金永远小于 100% 名义价值),符合全仓模式逻辑;计算页主数字「爆仓价」另按 支撑价×(1−步长阈值×3) 算。

## 工具脚本

工程内的构建/验证脚本都放在 `tools/`，命令式，用途与前置条件写在各自文件头。

- `tools/adb_ui_driver.mjs` — adb 薄封装：视图树 dump、按 id/文字/坐标点击、输入、截图、读 SharedPreferences。用法 `node tools/adb_ui_driver.mjs summary`；设备可用 `ADB`/`SERIAL` 环境变量覆盖。
- `tools/verify_mkt_stale_reentry.sh` — 行情页「退出再进还是旧数据」的回归验证（重入闸按数据年龄重取）。用法 `bash tools/verify_mkt_stale_reentry.sh`；需模拟器在线，脚本自开/关飞行模式。
- `tools/build-install-verify.ps1` — 「Android Studio 口径」构建 → 装机 → 取证管线。需 Windows + PowerShell 5.1。
- `tools/fav_suggest_verify.ps1` — 候选列表改版（搜索+添加）的真机独立验证。需 Windows + PowerShell 5.1 + emulator-5554。
- `tools/verify_mkt_suggest_20261011.mjs` — 从 MktSuggest.kt 解析条目表并断言命中率。纯源码断言，无需设备。
- `tools/adb-net-proxy.mjs` — 模拟器 NAT 出网不通时，用 `adb reverse` + 设备全局代理把 HTTP/HTTPS 接到本机出口。用法 `node tools/adb-net-proxy.mjs [18080]`；需设备在线且 `adb root`；Ctrl+C 自动清代理与反向端口。

