#!/usr/bin/env node
// web <url> [--size WxH] [--shot file.png] [--html] [--wait ms] [--js "code"]: loads a page in
// Chromium and prints its title, text and links. It starts clean each time and is
// signed in nowhere. For more, write a script with require("playwright-core").
const { chromium } = require("playwright-core");
process.stdout.on("error", () => process.exit(0)); // whoever was reading has had enough
const a = process.argv.slice(2), opt = (n) => { const i = a.indexOf(n); if (i < 0) return null; const v = a[i + 1]; a.splice(i, 2); return v; };
const flag = (n) => { const i = a.indexOf(n); if (i < 0) return false; a.splice(i, 1); return true; };
(async () => {
  const shot = opt("--shot"), wait = +(opt("--wait") || 0), js = opt("--js"), html = flag("--html");
  const size = a.includes("--size") ? opt("--size") : "1200x900";
  if (!/^[1-9]\d{0,4}x[1-9]\d{0,4}$/.test(size) || !a[0]) { console.error("usage: web <url> [--size WxH] [--shot file.png] [--html] [--wait ms] [--js code]"); process.exit(2); }
  const b = await chromium.launch({ executablePath: "/usr/bin/chromium", args: ["--no-sandbox"] });
  const [width, height] = size.split("x").map(Number);
  const p = await b.newPage({ viewport: { width, height } });
  const r = await p.goto(/^[a-z]+:/.test(a[0]) ? a[0] : "https://" + a[0], { waitUntil: "domcontentloaded", timeout: 45000 });
  await p.waitForLoadState("networkidle", { timeout: 5000 }).catch(() => {});
  if (wait) await p.waitForTimeout(wait);
  const refused = r && r.status() >= 400;
  if (js && !refused) { const v = await p.evaluate(js); console.log(typeof v === "string" ? v : JSON.stringify(v, null, 1)); }
  else if (html) console.log(await p.content());
  else {
    console.log(`${await p.title()}\n${p.url()} (${r ? r.status() : "?"})\n`);
    console.log((await p.evaluate(() => document.body.innerText)).replace(/\n{3,}/g, "\n\n").trim());
    const links = await p.evaluate(() => [...new Map([...document.querySelectorAll("a[href^=http]")].map((x) => [x.href, x.innerText.trim().replace(/\s+/g, " ").slice(0, 80)])).entries()].filter((x) => x[1]).slice(0, 80));
    if (links.length) console.log("\nLinks:\n" + links.map(([h, t]) => `- ${t}: ${h}`).join("\n"));
  }
  if (refused) {
    console.error(`HTTP ${r.status()}: the site refused this browser`);
    process.exitCode = 1;
  }
  if (shot) { await p.screenshot({ path: shot }); console.log("saved " + shot); }
  await b.close();
})().catch((e) => { console.error("error: " + e.message.split("\n")[0]); process.exit(1); });
