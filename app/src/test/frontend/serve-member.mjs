import assert from "node:assert/strict";
import { writeFile } from "node:fs/promises";
import { join } from "node:path";
import { launchChrome, until } from "./chrome.mjs";

// The integration test passes cookies through stdin for this disposable profile only.
let input = "";
for await (const chunk of process.stdin) input += chunk;
const { origin, certificatePin, sid, expiredSid, grantSid, fixtureDate, fixtureIds } = JSON.parse(input);
const browser = await launchChrome(certificatePin);
try {
  const page = await browser.page();
  await page.send("Page.enable");
  await page.send("Emulation.setDeviceMetricsOverride", { width: 390, height: 844, deviceScaleFactor: 1, mobile: true });

  const navigate = (path = "/") => page.send("Page.navigate", { url: origin + path });
  const click = selector => page.evaluate(selector => document.querySelector(selector).click(), selector);
  const get = selector => page.evaluate(selector => document.querySelector(selector)?.textContent.trim(), selector);
  const waitText = (selector, value) => until(async () => (await get(selector))?.includes(value), value + " in " + selector);
  async function capture(name) {
    const directory = process.env.PICKOFF_FRONTEND_ARTIFACTS;
    if (!directory) return;
    const screenshot = await page.send("Page.captureScreenshot", { format: "png" });
    await writeFile(join(directory, name), Buffer.from(screenshot.data, "base64"));
  }
  const waitWallet = value => until(async () => (await get("#wallet-value")) === value, "wallet " + value);
  const setSession = async value => {
    const { success } = await page.send("Network.setCookie", {
      url: origin, name: "__Host-session", value, secure: true, httpOnly: true, sameSite: "Lax"
    });
    assert.equal(success, true);
  };
  async function selectRange(from, to) {
    await click("#range-toggle");
    await page.evaluate((from, to) => {
      document.querySelector("#fixture-from").value = from;
      document.querySelector("#fixture-to").value = to;
      document.querySelector("#custom-range-form").requestSubmit();
    }, from, to);
  }
  const field = (value, submits = 1) => page.evaluate((value, submits) => {
    document.querySelector('input[name="side"][value="HOME"]').click();
    document.querySelector("#prediction-stake").value = value;
    const form = document.querySelector(".prediction-form");
    for (let i = 0; i < submits; i++) form.requestSubmit();
  }, value, submits);
  const responseStatuses = route => page.evaluate(route =>
    performance.getEntriesByName(location.origin + route).map(entry => entry.responseStatus), route);
  const dateAfter = days => new Date(Date.parse(fixtureDate) + days * 86_400_000).toISOString().slice(0, 10);

  await navigate();
  await waitText("#pick-list", "로그인하면");
  await until(async () => (await responseStatuses("/api/v1/me")).includes(401), "anonymous profile 401");
  await click("#account .login");
  assert.deepEqual(await page.evaluate(() => [...document.querySelectorAll("#login-dialog a")].map(link =>
    link.pathname)), ["/api/v1/auth/kakao/authorize"]);
  await page.key("Escape", 27);

  await setSession(sid);
  await navigate();
  await waitWallet("1,000P");
  await setSession(expiredSid);
  await click("#open-ledger");
  await waitText("#dialog-content", "다시 로그인해 주세요.");
  assert.ok((await responseStatuses("/api/v1/me/ledger?limit=20")).includes(401));
  console.log("anonymous profile 401; expired member ledger 401 with login prompt");

  await setSession(sid);
  await navigate();
  await waitWallet("1,000P");
  await click("#edit-nickname");
  await page.evaluate(() => {
    document.querySelector("#nickname-input").value = "격리 브라우저 팬";
    document.querySelector(".nickname-form").requestSubmit();
  });
  await waitText("#dialog-content", "닉네임을 저장했습니다.");
  await page.key("Escape", 27);
  await waitText("#account", "격리 브라우저 팬");

  await selectRange(fixtureDate, dateAfter(31));
  await waitText("#range-error", "최대 31일");
  assert.ok(!(await responseStatuses("/api/v1/fixtures?fromDate=" + fixtureDate + "&toDate=" + dateAfter(31) + "&limit=100")).length);
  await click("#range-toggle");
  await selectRange(fixtureDate, dateAfter(30));
  const customRoute = "/api/v1/fixtures?fromDate=" + fixtureDate + "&toDate=" + dateAfter(30) + "&limit=100";
  await until(async () => (await responseStatuses(customRoute)).includes(200), "custom range");
  await page.evaluate(() => {
    document.querySelector('[data-sport="soccer"]').click();
    [...document.querySelectorAll("[data-league]")].find(button => /EPL|프리미어/.test(button.textContent)).click();
  });
  await waitText("#fixture-count", "2경기");
  assert.deepEqual(await responseStatuses(customRoute), [200]);
  console.log("31 inclusive days return 200; 32 days show validation without sending a request");

  await click('[data-fixture-id="' + fixtureIds[0] + '"]');
  await waitText("#fixture-detail", "예측 제출");
  const firstRoute = "/api/v1/fixtures/" + fixtureIds[0] + "/prediction";
  await field("0");
  await waitText("#prediction-stake-error", "1P 이상의 정수");
  await field("1001");
  await waitText("#prediction-stake-error", "사용 가능한 포인트");
  assert.deepEqual(await responseStatuses(firstRoute), []);
  await page.evaluate(route => {
    const original = window.fetch;
    window.fetch = async (...args) => {
      const response = await original(...args);
      if (args[0] === route && response.status >= 500) {
        window.pickoffUnexpectedPrediction = {
          status: response.status, path: route, requestId: response.headers.get("X-Request-Id")
        };
      }
      return response;
    };
  }, firstRoute);
  await field("1", 2);
  try {
    await waitText("#fixture-detail", "접수 완료");
  } catch (error) {
    const failure = await page.evaluate(() => window.pickoffUnexpectedPrediction);
    if (failure) throw new Error("Prediction response " + JSON.stringify(failure), { cause: error });
    throw error;
  }
  await waitWallet("999P");
  assert.deepEqual(await responseStatuses(firstRoute), [201]);

  const replay = await page.evaluate(async route => {
    const profile = await fetch("/api/v1/me").then(response => response.json());
    const response = await fetch(route, {
      method: "PUT", headers: { "Content-Type": "application/json", "X-CSRF-Token": profile.csrfToken },
      body: '{"roundNo":1,"side":"HOME","stakePoints":1}'
    });
    const receipt = await response.json();
    return { status: response.status, round: receipt.roundNo, stake: receipt.stakePoints };
  }, firstRoute);
  assert.deepEqual(replay, { status: 200, round: 1, stake: 1 });
  await waitWallet("999P");
  console.log("0P and overbalance blocked; 1P yields one 201 on double submit; same payload replays with 200");

  await click("#pick-list .pick-row");
  await waitText("#dialog-content", "1회차");
  await waitText("#dialog-content", "경기 대기");
  await waitText("#dialog-content", "확정 전");
  await page.key("Escape", 27);
  await click("#open-ledger");
  await waitText("#dialog-content", "예측 투입");
  await waitText("#dialog-content", "가입 지급");
  await page.key("Escape", 27);
  await click('nav a[href="/leaderboard"]');
  await waitText("#ranking-rows", "격리 브라우저 팬");
  await waitText("#ranking-as-of", "KST");
  assert.equal(await page.evaluate(() => location.pathname), "/leaderboard");
  await capture("ubuntu-ranking-390.png");
  await navigate();
  await waitWallet("999P");

  await click('[data-fixture-id="' + fixtureIds[1] + '"]');
  await waitText("#fixture-detail", "예측 제출");
  await click('[data-stake="all"]');
  assert.equal(await page.evaluate(() => document.querySelector("#prediction-stake").value), "999");
  await field("999");
  await waitWallet("0P");
  assert.deepEqual(await responseStatuses("/api/v1/fixtures/" + fixtureIds[1] + "/prediction"), [201]);
  await click('nav a[href="/my-predictions"]');
  await waitText("#available-points", "0P");
  await waitText("#unsettled-points", "1,000P");
  await waitText("#grant-eligibility", "10P 이하");
  assert.equal(await page.evaluate(() => document.querySelector("#claim-points").getAttribute("aria-disabled")), "true");
  await navigate();
  await waitWallet("0P");
  await click("#sign-out");
  await waitText("#member-status", "로그아웃했습니다.");
  assert.deepEqual(await responseStatuses("/api/v1/auth/logout"), [204]);
  await navigate();
  await waitText("#pick-list", "로그인하면");
  await until(async () => (await responseStatuses("/api/v1/me")).includes(401), "post-logout profile");
  await navigate("/my-predictions");
  await waitText("#gate-message", "로그인하면");
  await setSession(sid);
  await navigate("/my-predictions");
  await waitText("#gate-message", "로그인하면");

  await setSession(grantSid);
  await navigate("/my-predictions");
  await waitText("#prediction-history", "격리 홈");
  await waitText("#prediction-history", "미적중");
  await click("#prediction-history summary");
  await waitText(".receipt-content", "회차 마감 기록");
  await waitText("#available-points", "10P");
  await waitText("#unsettled-points", "0P");
  await page.evaluate(() => document.querySelector("#claim-points").focus());
  await page.key("Enter", 13);
  await waitText("#wallet-feedback", "50P를 받았습니다");
  await waitText("#available-points", "60P");
  await waitText("#grant-eligibility", "다시 받을 수 있는 시각");
  assert.equal(await page.evaluate(() => document.querySelector("#claim-points").getAttribute("aria-disabled")), "true");
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth));
  await capture("ubuntu-predictions-390.png");

  await page.send("Emulation.setDeviceMetricsOverride", { width: 1280, height: 900, deviceScaleFactor: 1, mobile: false });
  await page.send("Page.reload");
  await waitText("#available-points", "60P");
  await capture("ubuntu-predictions-1280.png");
  await click('nav a[href="/leaderboard"]');
  await waitText("#ranking-as-of", "KST");
  await capture("ubuntu-ranking-1280.png");
  console.log("prediction receipts, ledger, rankings and login state verified; 10P becomes 60P and remains 60P after reload");
} finally {
  await browser.close();
}
