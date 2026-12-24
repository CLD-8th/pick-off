import assert from "node:assert/strict";
import { mkdir, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { launchChrome, until } from "./chrome.mjs";

let input = "";
for await (const part of process.stdin) input += part;
const { origin, pin, sid, games, date, phase, fanBalance } = JSON.parse(input);
const directory = join("build", "reports", "league-browser");
await mkdir(directory, { recursive: true });
const browser = await launchChrome(pin);
try {
  const page = await browser.page();
  const width = phase === "place" ? 390 : 1280;
  await page.send("Emulation.setDeviceMetricsOverride", { width, height: 850, deviceScaleFactor: 1, mobile: width === 390 });
  await page.send("Network.setCookie", { url: origin, name: "__Host-session", value: sid, secure: true, httpOnly: true, sameSite: "Lax" });
  await page.send("Page.navigate", { url: origin + "/" });
  const click = selector => page.evaluate(s => document.querySelector(s).click(), selector);
  const waitText = (selector, text) => until(() => page.evaluate((s,t) => document.querySelector(s)?.textContent.includes(t),
    selector,text), text);
  await waitText("#wallet-value", phase === "place" ? "1,000P" : fanBalance.toLocaleString("ko-KR") + "P");
  if (phase === "place") {
    await click("#range-toggle");
    await page.evaluate(date => {
      document.querySelector("#fixture-from").value = date;
      const end = new Date(date + "T00:00Z");
      end.setUTCDate(end.getUTCDate()+1);
      document.querySelector("#fixture-to").value = end.toISOString().slice(0,10);
      document.querySelector("#custom-range-form").requestSubmit();
    },date);
    await until(() => page.evaluate(() =>
      document.querySelector("#fixture-list").getAttribute("aria-busy") === "false" &&
      [...document.querySelectorAll("[data-league]")].some(button => button.textContent === "NFL")
    ), "league schedule and filters");
    for (const game of games) {
      await page.evaluate(league => {
        const sport = { nba: "basketball", nfl: "american_football", nhl: "hockey" }[league];
        document.querySelector('[data-sport="' + sport + '"]').click();
        [...document.querySelectorAll("[data-league]")].find(button => button.textContent === league.toUpperCase()).click();
      },game.league);
      const selector = '[data-fixture-id="' + game.id + '"]';
      await page.evaluate(selector => {
        const expand = document.querySelector("#expand-schedule");
        while (!document.querySelector(selector) && !expand.hidden) expand.click();
      },selector);
      await until(() => page.evaluate(s => !!document.querySelector(s),selector),selector);
      await click(selector);
      await waitText("#fixture-detail", game.league === "nhl" ? "연장·승부치기 포함 최종 승자" : "연장 포함 최종 승자");
      if (game.league === "nfl") await waitText("#fixture-detail","최종 무승부 시 투입 포인트 전액 반환");
      assert.equal(await page.evaluate(() => !!document.querySelector("#fixture-detail .fixture-preview")),false);
      assert.deepEqual(await page.evaluate(() => [...document.querySelectorAll('.prediction-form input[name="side"]')].map(i=>i.value)),
        ["HOME","AWAY"]);
      assert.ok(await page.evaluate(() => {
        const options = document.querySelector(".prediction-form .odds").getBoundingClientRect();
        return options.width > 0 && options.left >= 0 && options.right <= document.documentElement.clientWidth;
      }));
      await writeFile(join(directory,game.league + "-market.png"),Buffer.from((await page.send("Page.captureScreenshot")).data,"base64"));
      await click('input[name="side"][value="' + game.side + '"]');
      await click('[data-stake="100"]');
      await click('.prediction-form button[type="submit"]');
      await waitText("#fixture-detail","접수 완료");
    }
  } else {
    await click("#all-picks");
    await until(() => page.evaluate(n => document.querySelectorAll("#prediction-history summary").length === n, games.length), "settled receipts");
    let refunds = 0;
    const wins = games.filter(game => game.league !== "nfl");
    for (let i = 0; i < games.length; i++) {
      const selector = "#prediction-history details[open] .receipt-content";
      await page.evaluate(i => document.querySelectorAll("#prediction-history summary")[i].click(), i);
      await waitText(selector, "회차 마감 기록");
      const text = await page.evaluate(s => document.querySelector(s).textContent, selector);
      if (text.includes("최종 무승부 · 투입 포인트 전액 반환")) {
        assert.ok(text.includes("100P"));
        refunds++;
      } else {
        const game = wins.findIndex(candidate => text.includes(candidate.payout + "P") && text.includes(candidate.score));
        assert.notEqual(game, -1, text);
        wins.splice(game, 1);
      }
      await writeFile(join(directory,"receipt-" + i + ".png"),Buffer.from((await page.send("Page.captureScreenshot")).data,"base64"));
      await page.evaluate(i => document.querySelectorAll("#prediction-history summary")[i].click(), i);
    }
    assert.equal(refunds,2);
    assert.deepEqual(wins, []);
  }
  console.log("League " + phase + " verified at " + width + "px");
} finally {
  await browser.close();
}
