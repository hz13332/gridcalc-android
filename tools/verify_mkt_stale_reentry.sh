#!/bin/bash
# tools/verify_mkt_stale_reentry.sh
#
# 行情页「退出去再进来，还是之前的数据」—— 回归验证脚本（2026-11-25）
#
# 背景：MktPanel 的重入闸（periodRow 的 onViewAttachedToWindow）修前只看**窗口**
#       （周期/根数）对不对，从不看**数据新不新** ⟹ 底部「行情」Tab 进场只走
#       showTab("mkt") 时，一个请求都不发，屏上会永远停着上一次的快照。
#       修后补了一条**数据年龄**判据：屏上这批超过缓存有效期（MktCache TTL）就重取一次。
#
# 跑法（Git Bash / MSYS）：
#   bash tools/verify_mkt_stale_reentry.sh
#   # A/B 对照（需要两个 apk：修复前 / 修复后）
#   PRE_APK=.../prefix.apk FIXED_APK=.../fixed.apk bash tools/verify_mkt_stale_reentry.sh
#
# 前置条件：
#   · 模拟器在线，ADB 可用（默认 D:/Android/Sdk/platform-tools/adb.exe + emulator-5554）
#   · 脚本自己开关飞行模式（需允许 settings put global airplane_mode_on）
#
# 写盘影响：只改模拟器飞行模式与 App 自己写的留底 SharedPreferences，不碰工程源码；
#           结束时会把飞行模式关掉。
set -u
ADB="${ADB:-D:/Android/Sdk/platform-tools/adb.exe}"
SERIAL="${SERIAL:-emulator-5554}"
PKG="cn.gridcalc.gridcalc"
HERE="$(cd "$(dirname "$0")" && pwd)"
DRIVER="${DRIVER:-$HERE/adb_ui_driver.mjs}"
PRE_APK="${PRE_APK:-}"
FIXED_APK="${FIXED_APK:-}"
TMP="$(mktemp -d)"
A() { "$ADB" -s "$SERIAL" "$@"; }
fetch_count() { A logcat -d -s MktFeed | grep -c "MktFeed"; }
dump_ui() { node "$DRIVER" summary 60 | grep -E "mkt_price|mkt_srcname|mkt_blkh_m"; }
saved_age_s() {
  A exec-out run-as "$PKG" cat shared_prefs/gridcalc_mk_v1.xml > "$TMP/mk.xml" 2>/dev/null || { echo 9999; return; }
  node -e 'const fs=require("fs");const s=fs.readFileSync(process.argv[1],"utf8");const i=s.indexOf("AAPL");const seg=s.slice(i,i+6000);const m=seg.match(/&quot;t&quot;:(\d+)/);const t=m?Number(m[1]):0;console.log(t?Math.floor((Date.now()-t)/1000):9999)' "$TMP/mk.xml"
}
airplane() {
  A shell cmd connectivity airplane-mode "$1" >/dev/null 2>&1
  sleep 3
  v="$(A shell settings get global airplane_mode_on | tr -d '\r')"
  if [ "$v" != "1" ] && [ "$1" = "enable" ]; then
    A shell settings put global airplane_mode_on 1
    A shell am broadcast -a android.intent.action.AIRPLANE_MODE --ez state true >/dev/null 2>&1
    sleep 3
  fi
  echo "airplane_mode_on=$(A shell settings get global airplane_mode_on | tr -d '\r')"
}
step() { echo; echo "== $* =="; }
step "device time: $(A shell date +%T)"
echo "saved snapshot age(s): $(saved_age_s)"
# ① 让留底本身超过 TTL（5 分钟），这样「屏上数据过期」这条判据才会成立
AGE="$(saved_age_s)"
if [ "$AGE" -lt 9999 ]; then
  W=$((480 - AGE)); [ "$W" -gt 0 ] && { echo "waiting ${W}s for the saved snapshot to age past the TTL"; sleep "$W"; }
fi
airplane enable
run_build() {
  APK="$1"; LABEL="$2"
  [ -z "$APK" ] && return 1
  step "$LABEL build install"
  A install -r "$APK" | tail -1
  A shell am force-stop "$PKG"
  A logcat -c
  A shell am start -n "$PKG/.MainActivity" >/dev/null
  sleep 12
  echo "$LABEL launch fetch-count: $(fetch_count)"
  node "$DRIVER" tap-id tab_mkt >/dev/null
  sleep 8
  echo "$LABEL after tab-tap count: $(fetch_count)"
  dump_ui
  node "$DRIVER" tap-id tab_fav >/dev/null
  sleep 2
  node "$DRIVER" tap-id tab_mkt >/dev/null
  sleep 8
  echo "$LABEL after leave+reenter count: $(fetch_count)"
  dump_ui
}
if [ -n "$PRE_APK" ]; then run_build "$PRE_APK" "PRE-FIX"; fi
if [ -n "$FIXED_APK" ]; then run_build "$FIXED_APK" "FIXED"; fi
step "ONLINE end-to-end"
airplane disable
node "$DRIVER" tap-id tab_fav >/dev/null
sleep 2
node "$DRIVER" tap-id tab_mkt >/dev/null
sleep 15
dump_ui
A logcat -d -v time -s MktFeed | tail -5
echo "saved snapshot age(s): $(saved_age_s)"
step "DONE"
