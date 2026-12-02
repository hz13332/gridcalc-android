// tools/adb-net-proxy.mjs —— 把 adb 设备的全局 HTTP/HTTPS 流量代理到本机出口。
// 用途：模拟器 NAT 出网不通时，借 adb reverse + 设备全局代理让 App 走本机网络。
// 用法：node tools/adb-net-proxy.mjs [port=18080]；需设备在线且 adb root。
// 副作用：监听 127.0.0.1:<port>、执行 adb reverse、写设备 http_proxy；Ctrl+C 自动清理。
// 成本：常驻 1 个 Node 进程；不碰 App 源码；端口被占用时直接退出。
import http from "node:http";
import net from "node:net";
import { execFileSync } from "node:child_process";

const PORT = Number(process.argv[2] || 18080);
const ADB = process.env.ADB || "D:/Android/Sdk/platform-tools/adb.exe";
const SERIAL = process.env.SERIAL || "emulator-5554";
const adb = (...a) => execFileSync(ADB, ["-s", SERIAL, ...a], { encoding: "utf8", stdio: "pipe" });
const sh = (c) => adb("shell", c);
const stamp = () => new Date().toISOString().slice(11, 19);

function configure() {
  adb("root");
  adb("reverse", "tcp:" + PORT, "tcp:" + PORT);
  sh("settings put global http_proxy 127.0.0.1:" + PORT);
  sh("settings put global global_http_proxy_host 127.0.0.1");
  sh("settings put global global_http_proxy_port " + PORT);
}

function cleanup() {
  try { sh("settings put global http_proxy :0"); } catch {}
  try { sh("settings delete global global_http_proxy_host"); } catch {}
  try { sh("settings delete global global_http_proxy_port"); } catch {}
  try { adb("reverse", "--remove", "tcp:" + PORT); } catch {}
}

const fail = (socket, code, text) => {
  try { socket.end("HTTP/1.1 " + code + " " + text + "\r\nConnection: close\r\n\r\n"); } catch {}
};

const server = http.createServer((req, res) => {
  let url = req.url || "/";
  let target = req.headers.host || "";
  if (/^https?:\/\//i.test(url)) {
    try { const u = new URL(url); target = u.host; url = u.pathname + u.search; } catch {}
  }
  const [host, portText] = String(target).split(":");
  const port = Number(portText || 80);
  console.log(stamp() + " HTTP " + req.method + " " + target + url);
  const up = http.request({ host, port, path: url, method: req.method, headers: req.headers }, (r) => {
    res.writeHead(r.statusCode || 502, r.headers);
    r.pipe(res);
  });
  up.on("error", (e) => { console.error(stamp() + " HTTP upstream " + host + " " + e.message); fail(res.socket, 502, "Bad Gateway"); });
  req.pipe(up);
});

server.on("connect", (req, client, head) => {
  const [host, portText] = String(req.url || "").split(":");
  const port = Number(portText || 443);
  console.log(stamp() + " CONNECT " + host + ":" + port);
  let connected = false;
  const up = net.connect(port, host, () => {
    connected = true;
    client.write("HTTP/1.1 200 Connection Established\r\n\r\n");
    if (head && head.length) up.write(head);
    client.pipe(up);
    up.pipe(client);
  });
  up.on("error", (e) => {
    console.error(stamp() + " CONNECT upstream " + host + " " + e.message);
    if (!connected) fail(client, 502, "Bad Gateway"); else client.destroy();
  });
  client.on("error", () => up.destroy());
});

server.on("clientError", (err, socket) => fail(socket, 400, "Bad Request"));

try {
  configure();
  server.listen(PORT, "127.0.0.1", () => {
    console.log("adb-net-proxy listening 127.0.0.1:" + PORT + " -> device " + SERIAL);
  });
} catch (e) {
  console.error("启动失败: " + String(e?.message || e));
  cleanup();
  process.exit(1);
}

const stop = () => { cleanup(); server.close(() => process.exit(0)); };
process.on("SIGINT", stop);
process.on("SIGTERM", stop);
