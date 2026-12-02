// tools/adb_ui_driver.mjs —— adb 驱动小工具：dump/tap/type/shot/prefs 的薄封装。
// 2026-11-25 起登记为工程工具（见 README「工具脚本」一节）。
// 用法：node tools/adb_ui_driver.mjs <launch|summary|tap-id|tap-text|tap-xy|type|clear|back|shot|prefs|keys> [参数]
// 环境变量：ADB（adb 可执行文件）、SERIAL（设备序列号）可覆盖默认值。
import { execFileSync } from "node:child_process";
import { writeFileSync } from "node:fs";

const ADB = process.env.ADB || "D:/Android/Sdk/platform-tools/adb.exe";
const SERIAL = process.env.SERIAL || "emulator-5554";
const PKG = "cn.gridcalc.gridcalc";
const adb = (...a) => execFileSync(ADB, ["-s", SERIAL, ...a], { encoding: "utf8", maxBuffer: 64 * 1024 * 1024 });
const sh = (c) => adb("shell", c);
const sleep = (ms) => Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms);

function dump() {
  for (let i = 0; i < 3; i++) {
    try {
      sh("uiautomator dump /sdcard/ui.xml >/dev/null 2>&1");
      const x = sh("cat /sdcard/ui.xml");
      if (x.includes("<node")) return x;
    } catch (e) {}
    sleep(700);
  }
  throw new Error("uiautomator dump 失败");
}

function nodes(xml) {
  const out = [];
  for (const m of xml.matchAll(/<node\b([^>]*)>/g)) {
    const a = m[1];
    const g = (k) => {
      const r = new RegExp('(?:^|\\s)' + k + '="([^"]*)"').exec(a);
      return r ? r[1] : "";
    };
    const b = /\[(\d+),(\d+)\]\[(\d+),(\d+)\]/.exec(g("bounds"));
    if (!b) continue;
    const [, x1, y1, x2, y2] = b.map(Number);
    out.push({
      text: g("text"), id: g("resource-id").replace("cn.gridcalc.gridcalc:id/", ""),
      desc: g("content-desc"), cls: g("class").split(".").pop(),
      click: g("clickable") === "true" || g("long-clickable") === "true",
      cx: (x1 + x2) >> 1, cy: (y1 + y2) >> 1, x1, y1, x2, y2,
    });
  }
  return out;
}

const cmd = process.argv[2] || "";
const arg = process.argv[3] || "";

if (cmd === "launch") {
  sh("am force-stop " + PKG);
  sleep(600);
  console.log(sh("am start -W -n " + PKG + "/.MainActivity").trim());
  sleep(2500);
  console.log("launched");
} else if (cmd === "summary") {
  const ns = nodes(dump());
  const rows = ns.filter((n) => n.text || n.id || n.desc);
  console.log("nodes=" + ns.length + " shown=" + rows.length);
  rows.slice(0, Math.max(60, Number(arg) || 0)).forEach((n, i) => {
    console.log([i, n.id || "-", JSON.stringify(n.text || n.desc || "-"), n.cls, n.click ? "CLICK" : "", n.cx + "," + n.cy].join(" | "));
  });
} else if (cmd === "tap-id" || cmd === "tap-text") {
  const ns = nodes(dump());
  const hit = cmd === "tap-id"
    ? ns.filter((n) => n.id === arg && n.click).concat(ns.filter((n) => n.id === arg))
    : ns.filter((n) => (n.text || n.desc) === arg).concat(ns.filter((n) => (n.text || n.desc).includes(arg)));
  if (!hit.length) { console.log("MISS " + cmd + " " + arg); process.exit(2); }
  const n = hit[0];
  sh("input tap " + n.cx + " " + n.cy);
  console.log("tap " + (n.id || n.text) + " @ " + n.cx + "," + n.cy);
  sleep(700);
} else if (cmd === "tap-xy") {
  const [x, y] = arg.split(",").map(Number);
  sh("input tap " + x + " " + y);
  console.log("tap @ " + x + "," + y);
  sleep(700);
} else if (cmd === "type") {
  sh("input text " + JSON.stringify(arg).replace(/^"|"$/g, "").replace(/ /g, "%s"));
  console.log("typed " + arg);
  sleep(400);
} else if (cmd === "clear") {
  // 连续 40 个退格清空聚焦输入框
  sh("input keyevent KEYCODE_MOVE_END");
  let k = "";
  for (let i = 0; i < 40; i++) k += "KEYCODE_DEL ";
  sh("input keyevent " + k);
  console.log("cleared");
  sleep(300);
} else if (cmd === "back") {
  sh("input keyevent KEYCODE_BACK");
  console.log("back");
  sleep(900);
} else if (cmd === "shot") {
  const buf = execFileSync(ADB, ["-s", SERIAL, "exec-out", "screencap", "-p"], { maxBuffer: 64 * 1024 * 1024 });
  writeFileSync(arg, buf);
  console.log("shot -> " + arg + " " + buf.length + "B");
} else if (cmd === "prefs" || cmd === "keys") {
  let xml = "";
  try { xml = sh("run-as " + PKG + " cat shared_prefs/gridcalc.xml"); }
  catch (e) { console.log("run-as 失败: " + String(e).slice(0, 200)); process.exit(3); }
  const rows = [...xml.matchAll(/<string name="([^"]+)">([^<]*)<\/string>/g)].map((m) => [m[1], m[2]]);
  if (cmd === "keys") {
    rows.filter(([k]) => k.startsWith("seg") || k.startsWith("mkt_last_sym"))
      .forEach(([k, v]) => console.log(k + " = " + (v.length > 120 ? v.slice(0, 120) + "…" : v)));
    console.log("-- 总键数 " + rows.length);
  } else {
    rows.forEach(([k, v]) => console.log(k + " = " + (v.length > 80 ? v.slice(0, 80) + "…" : v) + (k.startsWith("seg_snap") ? "  [" + v.length + " chars]" : "")));
  }
} else {
  console.log("用法: node segdrive.mjs launch|summary|tap-id|tap-text|tap-xy|type|clear|back|shot|prefs|keys [arg]");
}
