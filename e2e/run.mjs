// End-to-end check in headless Chrome: builds nothing, so run `npm run build`
// first. Generates a small test clip with ffmpeg, starts the server without an
// API key, opens the app with ?selftest, loads the clip, runs the in-page
// checks (the assistant uses a fake API), checks the server's protections and
// saves a screenshot.
//
//   node e2e/run.mjs [--headful] [--keep]
import { spawn, execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import http from "node:http";
import puppeteer from "puppeteer-core";

const root = path.resolve(path.dirname(new URL(import.meta.url).pathname), "..");
const out = path.join(root, "e2e", "out");
fs.mkdirSync(out, { recursive: true });
const port = 8799;
const headful = process.argv.includes("--headful");
const chrome = process.env.CHROME ||
  ["/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
   "/Applications/Chromium.app/Contents/MacOS/Chromium"].find((p) => fs.existsSync(p));

const clip = path.join(out, "testclip.mp4");
if (!fs.existsSync(clip)) {
  execFileSync("ffmpeg", ["-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=24:duration=3",
    "-f", "lavfi", "-i", "sine=frequency=440:duration=3", "-c:v", "libx264", "-pix_fmt", "yuv420p",
    "-c:a", "aac", "-shortest", clip]);
}

const env = { ...process.env };
delete env.ANTHROPIC_API_KEY;
const server = spawn("node", [path.join(root, "out", "server.js"), "--port", String(port)], { env, stdio: ["ignore", "pipe", "inherit"] });
await new Promise((res) => server.stdout.once("data", res));

function request(opts, body) {
  return new Promise((res, rej) => {
    const r = http.request({ host: "127.0.0.1", port, ...opts }, (resp) => {
      let d = ""; resp.on("data", (c) => (d += c)); resp.on("end", () => res({ status: resp.statusCode, headers: resp.headers, body: d }));
    });
    r.on("error", rej);
    if (body) r.write(body);
    r.end();
  });
}

const failures = [];
const expect = (name, ok, detail = "") => {
  console.log(`${ok ? "PASS" : "FAIL"} ${name}${ok ? "" : " -- " + detail}`);
  if (!ok) failures.push(name);
};

// --- server protections -------------------------------------------------------------
{
  const page = await request({ path: "/" });
  const token = /name="overlay-token" content="([0-9a-f]+)"/.exec(page.body)?.[1];
  expect("server: the page carries a per-launch token", !!token && token.length === 48);
  expect("server: the page has a strict CSP", /script-src 'self'/.test(page.headers["content-security-policy"]) &&
    !/unsafe-eval/.test(page.headers["content-security-policy"]));
  const w = await request({ path: "/js/worker.js" });
  expect("server: the worker gets no network and no eval", w.headers["content-security-policy"] === "default-src 'none'; script-src 'self'");
  const noTok = await request({ path: "/api/messages", method: "POST", headers: { "content-type": "application/json" } }, "{}");
  expect("server: API calls without the token are refused", noTok.status === 403, String(noTok.status));
  const xo = await request({ path: "/api/messages", method: "POST", headers: { "x-overlay-token": token, origin: "http://evil.example" } }, "{}");
  expect("server: API calls from another origin are refused", xo.status === 403, String(xo.status));
  const rebind = await request({ path: "/", headers: { host: "evil.example:" + port } });
  expect("server: a foreign Host header is refused (DNS rebinding)", rebind.status === 421, String(rebind.status));
  const nokey = await request({ path: "/api/messages", method: "POST", headers: { "x-overlay-token": token, "content-type": "application/json" } }, "{}");
  expect("server: without a key the proxy says so", nokey.status === 503, String(nokey.status));
  const trav = await request({ path: "/../package.json" });
  expect("server: no path traversal", trav.status === 404, String(trav.status));
}

// --- the app ------------------------------------------------------------------------------
const browser = await puppeteer.launch({
  executablePath: chrome, headless: !headful,
  args: ["--autoplay-policy=no-user-gesture-required", "--window-size=1500,950"],
  defaultViewport: { width: 1500, height: 950 },
});
const page = await browser.newPage();
const consoleErrors = [];
page.on("console", (m) => { if (m.type() === "error") consoleErrors.push(m.text()); });
page.on("pageerror", (e) => consoleErrors.push(String(e)));
page.on("response", (resp) => { if (resp.status() >= 400) consoleErrors.push(`HTTP ${resp.status()} ${resp.url()}`); });
await page.goto(`http://127.0.0.1:${port}/?selftest`, { waitUntil: "load" });
await page.waitForFunction(() => window.__selftest && window.overlaySelftest, { timeout: 15000 });

const input = await page.$("#open-video");
await input.uploadFile(clip);
await page.waitForFunction(() => document.querySelector(".log-bar")?.textContent.includes("video testclip.mp4"), { timeout: 15000 });

const t0 = Date.now();
await page.evaluate(() => window.overlaySelftest());
await page.waitForFunction(() => window.__selftest.done, { timeout: 180000, polling: 250 });
const r = await page.evaluate(() => window.__selftest);
for (const [name, ok, detail] of r.results) expect(name, ok, detail);
console.log(`in-page: ${r.passed} passed, ${r.failed} failed (${((Date.now() - t0) / 1000).toFixed(1)} s)`);

// Play a moment and measure the preview's frame rate.
await page.evaluate(() => { window.__frames = 0; const c = document.querySelector(".preview canvas");
  const ctx = c.getContext("2d"); const orig = ctx.clearRect.bind(ctx); ctx.clearRect = (...a) => { window.__frames++; return orig(...a); }; });
await page.click(".transport .play");
await new Promise((res) => setTimeout(res, 1500));
const frames = await page.evaluate(() => window.__frames);
await page.click(".transport .play");
expect("preview: playback redraws at least 15 fps", frames / 1.5 >= 15, `${(frames / 1.5).toFixed(1)} fps`);

await page.evaluate(() => { const s = document.querySelector(".transport .scrub"); });
await page.screenshot({ path: path.join(out, "app.png") });
const unexpected = consoleErrors.filter((e) => !/FAIL|watchdog|no canned reply|read-only|boom|run bad|load bad_gui|already exists|fontsize/.test(e));
expect("no unexpected console errors", unexpected.length === 0, unexpected.slice(0, 5).join(" | "));

await browser.close();
server.kill();
console.log(failures.length ? `\n${failures.length} FAILED` : "\nall passed");
process.exit(failures.length ? 1 : 0);
