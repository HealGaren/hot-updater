// Fresh-installs <apks>, launches the app, lets the OTA download, relaunches
// into it and prints what the device fetched from storage.
// usage: node repro/measure.mjs <label> <file.apks>
import { execFileSync } from "node:child_process";
import { readFileSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { setTimeout as sleep } from "node:timers/promises";

const [label, apks] = process.argv.slice(2);
const pkg = "com.hotupdaterexample";
const log = fileURLToPath(new URL(".run/requests.ndjson", import.meta.url));
const serial = process.env.ANDROID_SERIAL ? ["-s", process.env.ANDROID_SERIAL] : [];
const adb = (...args) => execFileSync("adb", [...serial, ...args], { encoding: "utf8" });
const tryAdb = (...args) => {
  try {
    return adb(...args);
  } catch {
    return "";
  }
};

tryAdb("uninstall", pkg);
for (const port of [38070, 38071]) adb("reverse", `tcp:${port}`, `tcp:${port}`);
execFileSync("java", [
  "-jar", process.env.BUNDLETOOL, "install-apks", `--apks=${apks}`,
  ...(process.env.ANDROID_SERIAL ? [`--device-id=${process.env.ANDROID_SERIAL}`] : []),
], { stdio: "inherit" });
const installed = adb("shell", "pm", "path", pkg).trim().split("\n").map((l) => l.split("/").pop().trim());
const density = adb("shell", "wm", "density").trim();
writeFileSync(log, "");
adb("shell", "am", "start", "-W", "-n", `${pkg}/.MainActivity`);

// The OTA downloads in the background, then runs from the next launch on.
const size = () => readFileSync(log, "utf8").length;
for (let last = -1, idle = 0, i = 0; i < 60 && idle < 5; i++) {
  await sleep(1000);
  idle = size() > 0 && size() === last ? idle + 1 : 0;
  last = size();
}
adb("shell", "am", "force-stop", pkg);
adb("shell", "am", "start", "-W", "-n", `${pkg}/.MainActivity`);
let screen = "";
for (let i = 0; i < 8 && !/JS: OTA/.test(screen); i++) {
  await sleep(1000);
  tryAdb("shell", "uiautomator", "dump", "/sdcard/ui.xml");
  screen = tryAdb("shell", "cat", "/sdcard/ui.xml");
}
const running = /JS: [^"]*/.exec(screen)?.[0] ?? "unknown";
const rows = readFileSync(log, "utf8").trim().split("\n").filter(Boolean).map((l) => JSON.parse(l));
// Only the app uses OkHttp; the server reads the manifest with the AWS SDK.
const gets = rows.filter((r) => r.method === "GET" && r.status < 300 && /^okhttp/.test(r.agent));
const manifestKey = gets.find((r) => r.path.endsWith("/manifest.json"))?.path;
const { assets } = JSON.parse(readFileSync(new URL(`.run/s3${manifestKey}`, import.meta.url), "utf8"));
// Storage paths are content hashes; the manifest names them.
const names = new Map(
  Object.entries(assets).flatMap(([name, a]) =>
    [a.fileHash, a.downloadFileHash].filter(Boolean).map((hash) => [hash, name]),
  ),
);
const kind = (p) => {
  if (p.endsWith("/manifest.json")) return "manifest";
  if (p.endsWith("/bundle.tar.br")) return "archive (every file)";
  const name = names.get(/[0-9a-f]{64}/.exec(p)?.[0]) ?? p;
  return name.includes("/") ? name.split("/")[0] : name;
};
const byKind = {};
for (const r of gets) {
  const entry = (byKind[kind(r.path)] ??= { files: 0, bytes: 0 });
  entry.files += 1;
  entry.bytes += r.bytes;
}
const files = gets.filter((r) => kind(r.path) !== "manifest");
console.log(JSON.stringify({
  label, density, installed, running, manifestFiles: Object.keys(assets).length,
  files: files.length, bytes: files.reduce((n, r) => n + r.bytes, 0), byKind,
}, null, 2));
if (!running.startsWith("JS: OTA")) process.exitCode = 1;
