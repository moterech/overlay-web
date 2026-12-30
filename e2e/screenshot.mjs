// Make docs/screenshot.png: the demo composition and the Title Tool, built
// through the UI the way a user would (no video, so the placeholder shows).
//   npm run build && node e2e/screenshot.mjs
import { spawn } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import puppeteer from "puppeteer-core";

const root = path.resolve(path.dirname(new URL(import.meta.url).pathname), "..");
const port = 8798;
const chrome = process.env.CHROME ||
  ["/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
   "/Applications/Chromium.app/Contents/MacOS/Chromium"].find((p) => fs.existsSync(p));
const env = { ...process.env };
delete env.ANTHROPIC_API_KEY;
const server = spawn("node", [path.join(root, "out", "server.js"), "--port", String(port)], { env, stdio: ["ignore", "pipe", "inherit"] });
await new Promise((res) => server.stdout.once("data", res));

const browser = await puppeteer.launch({ executablePath: chrome, headless: true, defaultViewport: { width: 1440, height: 860, deviceScaleFactor: 2 } });
const page = await browser.newPage();
page.setDefaultTimeout(8000);
const step = (m) => console.log("step:", m);
await page.goto(`http://127.0.0.1:${port}/`, { waitUntil: "load" });
const click = (text, scope = "") => page.locator(`${scope} button::-p-text(${text})`).click();
const pause = (ms) => new Promise((r) => setTimeout(r, ms));

async function addExample(name, action) {
  await page.waitForSelector(".scripts .col:first-child select");
  await page.select(".scripts .col:first-child select", name);
  await pause(200);
  await click(action, ".modal");
  await pause(600);
}

try {
  step('click("Scripts");\nawait addExample');
  await click("Scripts");
  await addExample("setup_demo", "Run");
  step('page.waitForSelector(".modal h3');
  await page.waitForSelector(".modal h3::-p-text(Bulk edit)");
  step('click("Approve")');
  await click("Approve");
  await pause(400);
  step('addExample("title_tool"');
  await addExample("title_tool", "Activate");
  await click("Close");
  step('page.waitForSelector(".toolwin")');
  await page.waitForSelector(".toolwin");
  step('page.locator(".layers li');
  await page.locator(".layers li::-p-text(title)").click();
  // Move the playhead the way a user drag does (React listens to "input").
  await page.evaluate(() => {
    const el = document.querySelector(".transport .scrub");
    Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value").set.call(el, "1500");
    el.dispatchEvent(new Event("input", { bubbles: true }));
  });
  // Park the tool window at the right edge of the preview.
  const bar = await page.$eval(".toolwin-title", (e) => { const r = e.getBoundingClientRect(); return [r.x + 60, r.y + 10]; });
  const pv = await page.$eval(".preview", (e) => { const r = e.getBoundingClientRect(); return [r.right, r.top]; });
  await page.mouse.move(bar[0], bar[1]);
  await page.mouse.down();
  await page.mouse.move(pv[0] - 420 + 60, pv[1] + 10, { steps: 8 });
  await page.mouse.up();
  await pause(500);
  step('page.type(');
  await page.type(".chat textarea", "Make the lower third slide in faster and add a matching logo badge");
  await pause(300);
  fs.mkdirSync(path.join(root, "docs"), { recursive: true });
  await page.screenshot({ path: path.join(root, "docs", "screenshot.png") });
} catch (e) {
  console.error("FAILED:", e.message);
  fs.mkdirSync(path.join(root, "e2e", "out"), { recursive: true });
  await page.screenshot({ path: path.join(root, "e2e", "out", "screenshot-fail.png") }).catch(() => {});
  process.exitCode = 1;
} finally {
  await browser.close();
  server.kill();
}
if (!process.exitCode) console.log("docs/screenshot.png written");
