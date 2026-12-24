import assert from "node:assert/strict";
import { readFile, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { extname, resolve, sep } from "node:path";
import { setTimeout as pause } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { after, before, test } from "node:test";
import { launchChrome, until } from "./chrome.mjs";

const app = resolve(process.env.PICKOFF_STATIC_ROOT ??
  fileURLToPath(new URL("../../main/resources/static", import.meta.url)));
const largeStake = "12345678901234567890123456789012345678";
const fixture = {
  fixtureId: "101", leagueId: "1", home: { name: "Seoul E-Land" }, away: { name: "Gwangju FC" },
  startsAt: "2026-12-13T10:00:00Z", phase: "SCHEDULED", marketState: "OPEN",
  closesAt: "2026-12-13T09:55:00Z", acceptingPredictions: true, score: null
};
const nextFixture = {
  ...fixture, fixtureId: "201", home: { name: "Suwon FC" }, startsAt: "2026-12-14T10:00:00Z",
  closesAt: "2026-12-14T09:55:00Z"
};
const unavailable = { state: "UNAVAILABLE", checkedAt: null, data: null };
const detail = {
  ...fixture, market: { roundNo: 2, state: "OPEN", closesAt: fixture.closesAt, closedAt: null,
    odds: { HOME: "9.75", DRAW: "3.00", AWAY: "2.55" } },
  preview: { standings: unavailable, h2h: unavailable, lineups: unavailable }, result: null
};
const receipt = {
  fixtureId: fixture.fixtureId, predictionId: "901", roundNo: 1,
  settlementStage: "ON_HOLD", holdReason: "SCORE_CONFLICT",
  nextCheckAt: "2026-12-14T12:15:00Z", refundEligibleAt: "2026-12-15T12:00:00Z",
  side: "HOME", stakePoints: largeStake, appliedOdds: "2.55", status: "OPEN", result: null,
  settledPoints: null, placedAt: "2026-12-13T03:40:00Z", settledAt: null,
  sealedRound: {
    market: { roundNo: 1, state: "CLOSED", closesAt: fixture.closesAt, closedAt: "2026-12-13T09:56:00Z",
      bookmaker: "경기 배당", odds: { HOME: "2.55", DRAW: "3.20", AWAY: "2.70" } },
    preview: {
      standings: unavailable, lineups: unavailable,
      h2h: { state: "CONFIRMED", checkedAt: "2026-12-13T06:30:00Z", data: {
        matches: [{ date: "2022-08-01", homeName: "Seoul E-Land", awayName: "Gwangju FC", homeScore: 2, awayScore: 1 }]
      } }
    }
  }
};

let chrome;
before(async () => { chrome = await launchChrome(); });
after(async () => { await chrome?.close(); });

const pageOf = items => ({ items, nextCursor: null });

function json(data, status = 200, headers = {}) {
  return { status, headers: { "Content-Type": "application/json", ...headers }, body: JSON.stringify(data) };
}

function integerReceipt(pick, status = 200) {
  const result = json(pick, status);
  result.body = result.body.replace(/("stakePoints":)"(\d+)"/g, (_match, key, digits) => key + digits);
  return result;
}

function problem(code, status, headers) {
  return json({ code, status }, status, headers);
}

const emblemPath = /^\/api\/v1\/teams\/(\d+)\/emblem$/;
const emblemPng = {
  status: 200, headers: { "Content-Type": "image/png", "Cache-Control": "public, max-age=3600" },
  body: Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNIqVgAAALAAX1NXFWGAAAAAElFTkSuQmCC", "base64")
};

function defaultResponse(url) {
  switch (url.pathname) {
    case "/api/v1/leagues":
      return json(pageOf([{ leagueId: "1", name: "대한민국 K리그1", sportCode: "soccer" }, { leagueId: "2", name: "다른 리그", sportCode: "soccer" }]));
    case "/api/v1/me": return problem("AUTH_REQUIRED", 401);
    case "/api/v1/fixtures": return json(pageOf([url.searchParams.get("date") === "2026-12-14" ? nextFixture : fixture]));
    case "/api/v1/fixtures/101": return json(detail);
    case "/api/v1/fixtures/101/predictions": return problem("PREDICTIONS_PRIVATE", 409);
    default: return problem("TEST_ROUTE_NOT_FOUND", 404);
  }
}

async function usingApp(t, route = () => null, clock = "2026-12-13T04:00:00Z", width = 390, entry = "/") {
  const calls = [];
  const types = { ".html": "text/html", ".js": "text/javascript", ".css": "text/css",
    ".woff2": "font/woff2", ".webp": "image/webp", ".png": "image/png" };
  const server = createServer(async (request, response) => {
    try {
      const url = new URL(request.url, "http://127.0.0.1");
      if (url.pathname.startsWith("/api/")) {
        let body = "";
        for await (const chunk of request) body += chunk;
        const call = { url, method: request.method, body, csrf: request.headers["x-csrf-token"] };
        calls.push(call);
        const { status, headers, body: reply } = (await route(call)) ?? defaultResponse(url);
        response.writeHead(status, headers).end(reply);
        return;
      }
      const documents = { "/": "index.html", "/my-predictions": "my-predictions.html", "/leaderboard": "leaderboard.html" };
      const local = resolve(app, documents[url.pathname] ?? "." + url.pathname);
      if (!local.startsWith(app + sep)) {
        response.writeHead(404).end();
        return;
      }
      const bytes = await readFile(local);
      response.writeHead(200, { "Content-Type": types[extname(local)] ?? "application/octet-stream" }).end(bytes);
    } catch (error) {
      if (!response.destroyed) response.writeHead(error.code === "ENOENT" ? 404 : 500).end();
    }
  });
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  t.after(() => {
    server.close();
    server.closeAllConnections();
  });
  const page = await chrome.page();
  t.after(() => page.close());
  await page.send("Page.enable");
  await page.send("Emulation.setDeviceMetricsOverride", { width, height: 844, deviceScaleFactor: 1, mobile: width < 820 });
  await page.send("Page.addScriptToEvaluateOnNewDocument", {
    source: "(" + (start => {
      const RealDate = Date;
      let offset;
      globalThis.setTestTime = value => { offset = RealDate.parse(value) - performance.now(); };
      setTestTime(start);
      const now = () => offset + performance.now();
      globalThis.Date = new Proxy(RealDate, {
        apply() { return new RealDate(now()).toString(); },
        construct(target, args, newTarget) { return Reflect.construct(target, args.length ? args : [now()], newTarget); },
        get(target, key, receiver) { return key === "now" ? now : Reflect.get(target, key, receiver); }
      });
    }) + ")(" + JSON.stringify(clock) + ")"
  });
  await page.send("Page.navigate", { url: "http://127.0.0.1:" + server.address().port + entry });
  const get = selector => page.evaluate(selector => document.querySelector(selector)?.textContent.trim(), selector);
  const waitText = (selector, text) => until(async () => (await get(selector))?.includes(text), text + " in " + selector);
  const click = selector => page.evaluate(selector => document.querySelector(selector).click(), selector);
  await until(() => page.evaluate(() => Boolean(document.querySelector("main"))), "the schedule page");
  assert.equal(await page.evaluate(() => typeof setTestTime), "function", "the fixture clock was installed");
  return { ...page, calls, click, get, waitText };
}

const testOptions = { timeout: 12_000 };

async function saveScreenshot(view, name) {
  const directory = process.env.PICKOFF_FRONTEND_ARTIFACTS;
  if (!directory) return;
  const { data } = await view.send("Page.captureScreenshot", { format: "png" });
  await writeFile(resolve(directory, name), Buffer.from(data, "base64"));
}

test("열린 탭에서 KST 자정 뒤 오늘과 대표 경기를 갱신한다", testOptions, async t => {
  const view = await usingApp(t, undefined, "2026-12-13T14:59:57Z");
  await until(() => view.evaluate(() => document.querySelector("#schedule-date").dateTime === "2026-12-13"), "initial date");
  await view.waitText("#featured-title", "Suwon FC");
  assert.equal(await view.evaluate(() => document.querySelector("#schedule-date").dateTime), "2026-12-14");
  await view.click('[data-period="today"]');
  await view.waitText("#fixture-list", "Suwon FC");
});

test("고정 기간을 유지하며 KST 자정 뒤 대표 경기 날짜를 갱신한다", testOptions, async t => {
  const view = await usingApp(t);
  await view.waitText("#fixture-list", fixture.home.name);
  await view.click("#range-toggle");
  await view.evaluate(() => {
    document.querySelector("#fixture-from").value = "2026-12-12";
    document.querySelector("#fixture-to").value = "2026-12-13";
    document.querySelector("#custom-range-form").requestSubmit();
  });
  await view.waitText("#fixture-range", "12월 12일");
  const before = await view.get("#fixture-range");
  await view.evaluate(() => {
    setTestTime("2026-12-13T15:00:03Z");
    window.dispatchEvent(new Event("focus"));
  });
  await view.waitText("#featured-title", "Suwon FC");
  assert.equal(await view.get("#fixture-range"), before);
  assert.equal(await view.evaluate(() => document.querySelector("#schedule-date").dateTime), "2026-12-14");
});

test("자정을 넘겨 주간 범위가 바뀌면 이전 대표 경기 응답을 무시한다", testOptions, async t => {
  const gate = Promise.withResolvers();
  let oldResponse = false;
  const view = await usingApp(t, async ({ url }) => {
    if (url.pathname !== "/api/v1/fixtures") return null;
    if (url.searchParams.get("date") === "2026-12-13") {
      await gate.promise;
      oldResponse = true;
      return json(pageOf([fixture]));
    }
    if (url.searchParams.get("fromDate") === "2026-12-14") return json(pageOf([nextFixture]));
    return null;
  });
  t.after(() => gate.resolve());
  await until(() => view.calls.some(call => call.url.searchParams.get("date") === "2026-12-13"), "old date request");
  await view.click('[data-period="week"]');
  await view.waitText("#fixture-range", "12월 7일");
  await view.evaluate(() => {
    setTestTime("2026-12-13T15:00:10Z");
    window.dispatchEvent(new Event("focus"));
  });
  await view.waitText("#fixture-range", "12월 20일");
  await view.waitText("#fixture-list", "Suwon FC");
  await view.waitText("#featured-title", "Suwon FC");
  gate.resolve();
  await until(() => oldResponse, "the stale featured response");
  await view.evaluate(() => new Promise(resolve => setTimeout(resolve, 75)));
  assert.match(await view.get("#featured-title"), /Suwon FC/);
});

test("늦은 주간 응답이 최신 월간과 리그·상태 선택을 덮지 않는다", testOptions, async t => {
  const gate = Promise.withResolvers();
  let olderPending = false;
  let olderSent = false;
  const current = { ...fixture, fixtureId: "103", leagueId: "2", phase: "LIVE", home: { name: "최근 경기" } };
  const view = await usingApp(t, async ({ url }) => {
    if (url.pathname !== "/api/v1/fixtures" || !url.searchParams.has("fromDate")) return null;
    if (url.searchParams.get("fromDate") === "2026-12-07") {
      olderPending = true;
      await gate.promise;
      olderSent = true;
      return json(pageOf([{ ...fixture, home: { name: "늦은 경기" } }]));
    }
    return json(pageOf([fixture, current]));
  });
  t.after(() => gate.resolve());
  await view.waitText("#fixture-list", fixture.home.name);
  await view.click('[data-period="week"]');
  await until(() => olderPending, "the previous request");
  await view.waitText("#fixture-list", "일정을 불러오는 중");
  await view.click('[data-period="month"]');
  await view.evaluate(() => {
    document.querySelector('[data-league="2"]').click();
    document.querySelector('[data-filter="live"]').click();
  });
  await view.waitText("#fixture-list", "최근 경기");
  gate.resolve();
  await until(() => olderSent, "the late response");
  await view.evaluate(() => new Promise(resolve => setTimeout(resolve, 75)));
  assert.match(await view.get("#fixture-list"), /최근 경기/);
  assert.doesNotMatch(await view.get("#fixture-list"), /늦은 경기|Seoul E-Land/);
});

test("잘못된 종료일은 연결된 오류를 읽고 수정하면 상태를 지운다", testOptions, async t => {
  const view = await usingApp(t);
  await view.waitText("#fixture-list", fixture.home.name);
  await view.click("#range-toggle");
  const invalid = await view.evaluate(() => {
    const end = document.querySelector("#fixture-to");
    end.value = "2026-12-12";
    document.querySelector("#custom-range-form").requestSubmit();
    return [document.activeElement.id, end.getAttribute("aria-invalid"), end.getAttribute("aria-describedby")];
  });
  assert.deepEqual(invalid, ["fixture-to", "true", "range-error"]);
  const repaired = await view.evaluate(() => {
    const end = document.querySelector("#fixture-to");
    end.value = "2026-12-14";
    end.dispatchEvent(new Event("input", { bubbles: true }));
    return [end.hasAttribute("aria-invalid"), document.querySelector("#range-error").textContent];
  });
  assert.deepEqual(repaired, [false, ""]);
  await view.click("#custom-range-form button");
  await view.waitText("#fixture-range", "12월 14일");
});

test("일정 503은 Retry-After 뒤 재시도하고 오류와 빈 결과를 구분한다", testOptions, async t => {
  let hits = 0;
  const view = await usingApp(t, ({ url }) => {
    if (url.pathname !== "/api/v1/fixtures") return null;
    ++hits;
    if (hits === 1) return problem("SERVICE_BUSY", 503, { "Retry-After": "1" });
    if (hits === 2) return problem("TEMPORARY_ERROR", 502);
    return json(pageOf([]));
  });
  await view.waitText("#fixture-list", "경기 일정을 불러올 수 없습니다.");
  assert.match(await view.get("#fixture-list"), /잠시 후/);
  await view.click("#fixture-list button");
  assert.equal(hits, 1);
  await until(() => view.evaluate(() => {
    const retry = document.querySelector("#fixture-list button");
    return retry && !retry.disabled && retry.getAttribute("aria-disabled") !== "true";
  }), "retry window");
  await view.click("#fixture-list button");
  await until(() => hits === 2, "second attempt");
  await view.waitText("#fixture-list", "경기 일정을 불러올 수 없습니다.");
  assert.doesNotMatch(await view.get("#fixture-list"), /선택한 기간|잠시 후/);
  await view.click("#fixture-list button");
  await view.waitText("#fixture-list", "선택한 기간에 경기가 없습니다.");
  assert.equal(hits, 3);
});

test("경기 행의 이름이 화면과 같고 상세가 예측 행동을 보여 준 뒤 포커스를 돌린다", testOptions, async t => {
  const view = await usingApp(t);
  await view.waitText("#fixture-list", fixture.home.name);
  const { root } = await view.send("DOM.getDocument");
  const { nodeId } = await view.send("DOM.querySelector", { nodeId: root.nodeId, selector: ".fixture-row" });
  const { nodes } = await view.send("Accessibility.getPartialAXTree", { nodeId, fetchRelatives: false });
  const visible = await view.evaluate(() => {
    const children = [...document.querySelector(".fixture-row").children];
    return children.filter(node => !node.hasAttribute("aria-hidden")).map(node =>
      node.querySelector(".team-name")?.innerText ?? node.innerText).join(" ").replace(/\s+/g, " ");
  });
  assert.equal(nodes[0].name.value, visible);
  await view.evaluate(() => document.querySelector(".fixture-row").focus());
  await view.key("Enter", 13);
  await view.waitText("#fixture-detail", "로그인하고 예측");
  assert.equal(await view.evaluate(() => document.activeElement.id), "fixture-detail");
  await until(() => view.evaluate(() => {
    const bounds = document.querySelector("#fixture-detail [data-open-login]").getBoundingClientRect();
    return bounds.top >= 0 && bounds.bottom <= innerHeight + 1;
  }), "the prediction action inside the viewport");
  await view.key("Escape", 27);
  assert.equal(await view.evaluate(() => document.activeElement.dataset.fixtureId), fixture.fixtureId);
});

test("회원 조회 직후 세션이 만료되면 회원 영역을 비운다", testOptions, async t => {
  const view = await usingApp(t, ({url}) => {
    if (url.pathname === "/api/v1/me") return json({memberId: "7", nickname: "시험 운영자", csrfToken: "test", isOperator: true});
    if (url.pathname === "/api/v1/me/wallet") return problem("AUTH_REQUIRED", 401);
    if (url.pathname === "/api/v1/me/predictions") return json(pageOf([]));
  });
  await view.waitText("#member-status", "로그인이 만료");
  assert.equal(await view.evaluate(() => document.querySelector("#member-actions").hidden), true);
  assert.equal(await view.evaluate(() => document.querySelector("#pick-login").hidden), false);
});

test("운영 명령은 같은 본문으로 재시도하고 권한 회수 시 화면을 비운다", testOptions, async t => {
  let denied = false;
  const state = {fixtureId: "71", leagueId: "1", homeTeamId: "2", awayTeamId: "3", revision: 1, roundNo: 1, phase: "SCHEDULED"};
  const writes = [];
  const view = await usingApp(t, ({url, method, body}) => {
    if (url.pathname === "/api/v1/me") return json({memberId: "7", nickname: "운영자", csrfToken: "test", isOperator: true});
    if (url.pathname === "/api/v1/ops/fixtures/71" && method === "GET") {
      return denied ? problem("OPERATOR_REQUIRED", 403) : json(state);
    }
    if (url.pathname === "/api/v1/ops/fixtures/71/odds") {
      writes.push(body);
      return writes.length === 1 ? problem("UNAVAILABLE", 503) : json({commandId: JSON.parse(body).commandId, state: {...state, revision: 2}});
    }
  }, undefined, 390, "/ops.html");
  await view.waitText("#access", "운영자");
  await view.click('a[href="#register"]');
  await until(() => view.evaluate(() => !document.querySelector("#register").hidden), "등록 화면");
  await view.evaluate(() => document.querySelector('[name="seasonKey"]').focus());
  await view.send("Input.insertText", {text: "🏆".repeat(32)});
  assert.equal(await view.evaluate(() => Array.from(document.querySelector('[name="seasonKey"]').value).length), 32);
  await view.evaluate(() => { document.querySelector('[name="seasonKey"]').value = ""; });
  await view.send("Input.insertText", {text: "A".repeat(33)});
  assert.equal(await view.evaluate(() => document.querySelector('[name="seasonKey"]').validity.valid), false);
  await view.click('a[href="#fixtures"]');
  await until(() => view.evaluate(() => !document.querySelector("#fixtures").hidden), "경기 관리");
  await view.evaluate(() => {
    const f = document.querySelector("#lookup-fixture"); f.elements.fixtureId.value = "71"; f.requestSubmit();
  });
  await view.waitText("#fixture-state", "71");
  await view.evaluate(() => {
    const f = document.querySelector("#odds");
    for (const id of ["home", "draw", "away"]) f.elements[id].value = "2.50";
    f.elements.evidence.value = "배당 확인"; f.requestSubmit();
  });
  await until(() => view.evaluate(() => !document.querySelector("#recovery").hidden), "다시 확인");
  await view.click("#retry-command");
  await view.waitText("#feedback", "게시했습니다");
  assert.equal(writes.length, 2); assert.equal(writes[0], writes[1]);
  denied = true;
  await view.evaluate(() => document.querySelector("#lookup-fixture").requestSubmit());
  await view.waitText("#access", "권한이 회수");
  assert.equal(await view.get("#receipt-fields"), "");
  assert.equal(await view.evaluate(() => document.querySelector("#work").hidden), true);
});

function memberResponses({ url }) {
  if (url.pathname === "/api/v1/me") return json({ memberId: "40", nickname: "테스트 팬", csrfToken: "test-token" });
  if (url.pathname === "/api/v1/me/wallet") return json({ balance: largeStake });
  return null;
}

test("영수증은 옛 회차의 배당·프리뷰와 보류·0P 반환을 구분한다", testOptions, async t => {
  const oldGame = { ...receipt, fixtureId: "2322", homeTeamName: "Los Angeles Lakers", awayTeamName: "Utah Jazz" };
  const matchup = "Los Angeles Lakers vs Utah Jazz";
  const view = await usingApp(t, call => {
    const path = call.url.pathname;
    const settled = { ...receipt, predictionId: "902", settlementStage: "SETTLED", status: "LOST",
      holdReason: null, nextCheckAt: null, refundEligibleAt: null, settledPoints: "0", settledAt: "2026-12-14T15:00:00Z" };
    if (path === "/api/v1/me/predictions") return integerReceipt(pageOf([oldGame, settled]));
    if (path.endsWith("/901")) return integerReceipt(oldGame);
    if (path.endsWith("/902")) return integerReceipt(settled);
    return memberResponses(call);
  });
  await view.waitText("#pick-list .pick-row:first-child strong", matchup);
  await view.click(".fixture-row");
  await view.waitText("#fixture-detail", "9.75");
  await view.click("#pick-list .pick-row");
  await view.waitText("#dialog-content", matchup + " 1회차");
  const onHold = await view.get("#dialog-content");
  for (const expected of ["정산 보류", "점수 불일치", "반환액", "확정 전", "다음 확인", "환불 가능", "2.55", "2022.08.01"]) {
    assert.ok(onHold.includes(expected), expected);
  }
  assert.ok(onHold.includes(new Intl.NumberFormat("ko-KR").format(BigInt(largeStake))));
  assert.doesNotMatch(onHold, /9\.75/);
  const times = await view.evaluate(() => [...document.querySelectorAll("#dialog-content time")].map(t => t.dateTime));
  assert.ok(times.includes(receipt.nextCheckAt));
  assert.ok(times.includes(receipt.refundEligibleAt));
  assert.ok(await view.evaluate(() => {
    const dialog = document.querySelector("#info-dialog");
    return dialog.scrollWidth === dialog.clientWidth;
  }), "a receipt with 38 digits must fit the mobile dialog");
  await saveScreenshot(view, "06-mobile-receipt-on-hold.png");
  await view.key("Escape", 27);
  await view.waitText("#pick-list .pick-row:nth-child(2) strong", fixture.home.name + " vs " + fixture.away.name);
  await view.click("#pick-list .pick-row:nth-child(2)");
  await view.waitText("#dialog-content", "정산 완료");
  assert.match(await view.get("#dialog-content"), /반환액\s*0P/);
  await saveScreenshot(view, "07-mobile-receipt-zero-return.png");
});

test("38자리 예측은 503 뒤 마감이 지나도 같은 JSON 정수를 재전송한다", testOptions, async t => {
  const sent = [];
  const view = await usingApp(t, call => {
    const path = call.url.pathname;
    if (path === "/api/v1/me/predictions") return json(pageOf([]));
    if (path === "/api/v1/fixtures/101/prediction" && call.method === "PUT") {
      sent.push(call);
      if (sent.length === 1) return problem("SERVICE_BUSY", 503, { "Retry-After": "1" });
      return integerReceipt({ ...receipt, roundNo: 2, settlementStage: "AWAITING_MATCH", sealedRound: null });
    }
    return memberResponses(call);
  }, "2026-12-13T09:54:56Z");
  await view.waitText("#wallet-value", "P");
  await view.click("#featured-open");
  await view.waitText("#fixture-detail", "예측 제출");
  await view.evaluate(stake => {
    document.querySelector('input[name="side"][value="HOME"]').click();
    document.querySelector("#prediction-stake").value = stake;
    document.querySelector(".prediction-form").requestSubmit();
  }, largeStake);
  await until(() => sent.length === 1, "the first prediction");
  await view.waitText("#fixture-detail", "같은 내용으로 다시 확인");
  await view.click("#retry-prediction");
  assert.equal(sent.length, 1);
  await until(() => view.evaluate(closesAt => Date.now() >= Date.parse(closesAt), fixture.closesAt), "the fixture cutoff");
  await view.click("#retry-prediction");
  await view.waitText("#fixture-detail", "접수 완료");
  assert.equal(sent.length, 2);
  assert.equal(sent[0].body, '{"roundNo":2,"side":"HOME","stakePoints":' + largeStake + '}');
  assert.equal(sent[1].body, sent[0].body);
  assert.equal(sent[1].csrf, "test-token");
});

test("NFL 경기의 연장 기준과 두 선택지를 좁은 화면에서도 확인한다", testOptions, async t => {
  const nfl = { ...detail, sportCode: "american_football", market: { ...detail.market, basis: "INCLUDING_OVERTIME",
    odds: { HOME: "1.80", AWAY: "2.55" } } };
  const view = await usingApp(t, call => {
    if (call.url.pathname === "/api/v1/fixtures/101") return json(nfl);
    if (call.url.pathname === "/api/v1/me/wallet") return json({ balance: "1000" });
    if (call.url.pathname === "/api/v1/me/predictions") return json(pageOf([]));
    return memberResponses(call);
  });
  await view.waitText("#wallet-value", "1,000P");
  await view.click("#range-toggle");
  await view.evaluate(() => {
    document.querySelector("#fixture-from").value = "2026-12-13";
    document.querySelector("#fixture-to").value = "2026-12-14";
    document.querySelector("#custom-range-form").requestSubmit();
  });
  await view.waitText("#fixture-list", fixture.home.name);
  await view.click('[data-fixture-id="101"]');
  await view.waitText("#fixture-detail", "최종 무승부 시 투입 포인트 전액 반환");
  assert.equal(await view.evaluate(() => document.querySelectorAll("#fixture-detail .odds input").length), 2);
  assert.equal(await view.evaluate(() => document.querySelector("#fixture-detail .fixture-preview")), null);
  const bounds = await view.evaluate(() => {
    const panel = document.querySelector("#fixture-detail").getBoundingClientRect();
    const list = document.querySelector("#fixture-list").getBoundingClientRect();
    return { left: panel.left, right: Math.max(panel.right, list.right), width: document.documentElement.clientWidth };
  });
  assert.ok(bounds.left >= 0 && bounds.right <= bounds.width, JSON.stringify(bounds));
});

test("종목을 바꾸면 리그와 경기가 함께 바뀌고 상태 필터와 조합된다", testOptions, async t => {
  const leagues = ["soccer", "basketball", "american_football", "hockey"].map((sportCode, i) => ({
    leagueId: String(i + 1), sportCode, name: ["축구 리그", "NBA", "NFL", "NHL"][i]
  }));
  const view = await usingApp(t, ({url}) => {
    if (url.pathname === "/api/v1/leagues") return json(pageOf(leagues));
    if (url.pathname === "/api/v1/fixtures") return json(pageOf(leagues.map(league => ({
      ...fixture, fixtureId: league.leagueId, leagueId: league.leagueId, home: {name: league.name + " 홈"}
    }))));
  }, undefined, 320);
  await view.waitText("#fixture-count", "4경기");
  await view.evaluate(() => document.fonts.ready.then(() => true));
  assert.equal(await view.evaluate(() => new Set([...document.querySelectorAll("[data-sport]")]
    .map(button => Math.round(button.getBoundingClientRect().top))).size), 1);
  await view.click('[data-sport="basketball"]');
  await view.waitText("#fixture-count", "1경기");
  assert.equal(await view.get("#league-filter"), "전체 리그NBA");
  await view.click('[data-league="2"]');
  await view.click('[data-sport="hockey"]');
  await view.waitText("#fixture-list", "NHL 홈");
  assert.equal(await view.get("#league-filter"), "전체 리그NHL");
  await view.click('[data-sport="american_football"]');
  assert.equal(await view.get("#league-filter"), "전체 리그NFL");
  assert.equal(await view.get('#league-filter [aria-pressed="true"]'), "전체 리그");
  await view.click('[data-filter="live"]');
  await view.waitText("#fixture-list", "선택한 조건에 맞는 경기가 없습니다");
  await view.evaluate(() => location.reload());
  await view.waitText("#fixture-list", "필터 초기화");
  assert.equal(await view.get('#sport-filter [aria-pressed="true"]'), "미식축구");
  await view.click("#fixture-list .text-button");
  await view.waitText("#fixture-count", "4경기");
});

test("NHL 팀 로고를 대표 경기와 일정 및 상세에 표시한다", testOptions, async t => {
  const hockey = { ...fixture, leagueId: "9",
    home: { teamId: "71", name: "Boston Bruins" }, away: { teamId: "72", name: "Toronto Maple Leafs" } };
  const view = await usingApp(t, ({ url }) => {
    if (url.pathname === "/api/v1/leagues") return json(pageOf([{ leagueId: "9", name: "NHL", sportCode: "hockey" }]));
    if (url.pathname === "/api/v1/fixtures") return json(pageOf([hockey]));
    if (url.pathname === "/api/v1/fixtures/101") return json({
      ...detail, ...hockey, sportCode: "hockey",
      market: { ...detail.market, basis: "INCLUDING_OVERTIME", odds: { HOME: "1.80", AWAY: "2.55" } }
    });
    if (["71", "72"].includes(emblemPath.exec(url.pathname)?.[1])) return emblemPng;
  }, undefined, 1120);
  const expectLogos = selector => until(() => view.evaluate(root =>
    Array.from(document.querySelectorAll(root + " .has-emblem img"))
      .filter(image => image.naturalWidth > 0 && image.getBoundingClientRect().width > 0).length === 2, selector),
  selector + " NHL logos");
  await expectLogos("#featured-crests");
  await saveScreenshot(view, "frontend-nhl-emblems-desktop.png");
  await view.send("Emulation.setDeviceMetricsOverride", { width: 390, height: 844, deviceScaleFactor: 1, mobile: true });
  await view.waitText("#fixture-list", hockey.home.name);
  await view.evaluate(() => document.querySelector('[data-fixture-id="101"]').scrollIntoView());
  await expectLogos("#fixture-list");
  await view.click('[data-fixture-id="101"]');
  await expectLogos("#fixture-detail");
  const logoRequests = view.calls.map(({ url }) => emblemPath.exec(url.pathname)?.[1]).filter(Boolean);
  assert.deepEqual(logoRequests.sort(), ["71", "72"]);
  await saveScreenshot(view, "frontend-nhl-emblems-mobile.png");
});

test("같은 팀의 로고 요청을 공유하고 동시에 두 건까지만 읽는다", testOptions, async t => {
  const games = ["72", "73", "74"].map(teamId => ({
    ...fixture, fixtureId: teamId, home: { teamId: "71", name: "Boston Bruins" }, away: { ...fixture.away, teamId }
  }));
  const started = [];
  const responses = Promise.withResolvers();
  const view = await usingApp(t, async ({ url }) => {
    if (url.pathname === "/api/v1/fixtures") return json(pageOf(games));
    const id = emblemPath.exec(url.pathname)?.[1];
    if (!id) return;
    started.push(id);
    await responses.promise;
    return { ...emblemPng, headers: { ...emblemPng.headers, "Cache-Control": "no-store" } };
  }, undefined, 1120);
  try {
    await view.waitText("#fixture-count", "3경기");
    await view.evaluate(() => document.querySelector("#fixture-list").scrollIntoView());
    await until(() => started.length >= 2, "the first two emblem requests");
    await pause(150);
    assert.equal(started.length, 2);
  } finally {
    responses.resolve();
  }
  await until(() => view.evaluate(() => document.querySelectorAll("#fixture-list .has-emblem img").length === 6),
    "all fixture emblems");
  assert.deepEqual(started.sort(), ["71", "72", "73", "74"]);
});

test("로고 503은 Retry-After 뒤 자동 복구하고 404는 이니셜을 유지한다", testOptions, async t => {
  const teams = { home: { teamId: "71", name: "Boston Bruins" }, away: { teamId: "72", name: "Toronto Maple Leafs" } };
  const games = [{ ...fixture, ...teams }, { ...fixture, fixtureId: "102", marketState: "WAITING", acceptingPredictions: false,
    home: { ...fixture.home, teamId: "73" } }];
  const requests = [];
  const retries = [];
  let dateDeadline;
  let dateRetriedAt;
  const view = await usingApp(t, async ({ url }) => {
    if (url.pathname === "/api/v1/fixtures") return json(pageOf(games));
    const id = emblemPath.exec(url.pathname)?.[1];
    if (!id) return;
    requests.push(id);
    if (id === "72") return problem("TEAM_EMBLEM_NOT_FOUND", 404, { "Cache-Control": "no-store" });
    if (id === "71") {
      retries.push(performance.now());
      if (retries.length === 1) return problem("SERVICE_BUSY", 503, { "Retry-After": "1" });
      if (retries.length === 2) {
        const browserNow = await view.evaluate(() => Date.now());
        dateDeadline = Math.ceil((browserNow + 750) / 1000) * 1000;
        return problem("SERVICE_BUSY", 503, { "Retry-After": new Date(dateDeadline).toUTCString() });
      }
      dateRetriedAt = await view.evaluate(() => Date.now());
    }
    return emblemPng;
  }, undefined, 1120);
  await view.waitText("#fixture-count", "2경기");
  await view.evaluate(() => document.querySelector("#fixture-list").scrollIntoView());
  await until(() => view.evaluate(() => {
    const featured = document.querySelector("#featured-crests .crest:first-child img");
    const listed = document.querySelector('[data-fixture-id="101"] .crest img');
    return featured?.naturalWidth > 0 && listed?.naturalWidth > 0;
  }), "emblems after automatic retries");
  assert.equal(retries.length, 3);
  assert.ok(retries[1] - retries[0] >= 995);
  assert.ok(dateRetriedAt >= dateDeadline);
  const followingTeam = requests.indexOf("73");
  assert.ok(followingTeam >= 0 && followingTeam < requests.lastIndexOf("71"));
  assert.equal(requests.filter(id => id === "72").length, 1);
  assert.equal(await view.get("#featured-crests .crest:last-child"), "TML");
  assert.equal(await view.evaluate(() => document.querySelector("#featured-crests .crest:last-child img") !== null), false);
});

test("로고 503이 계속되면 자동 재시도 두 번으로 멈춘다", testOptions, async t => {
  const game = { ...fixture, home: { teamId: "71", name: "Boston Bruins" } };
  let requests = 0;
  const view = await usingApp(t, ({ url }) => {
    if (url.pathname === "/api/v1/fixtures") return json(pageOf([game]));
    if (url.pathname === "/api/v1/teams/71/emblem") {
      ++requests;
      return problem("SERVICE_BUSY", 503, { "Retry-After": requests < 3 ? "0" : "60" });
    }
  }, undefined, 1120);
  await until(() => requests >= 3, "the two automatic retries");
  await pause(150);
  assert.equal(requests, 3);
  assert.equal(await view.get("#featured-crests .crest:first-child"), "BB");
  await view.evaluate(() => setTestTime("2026-12-13T04:00:35Z"));
  await view.click('[data-filter="waiting"]');
  await view.click('[data-filter="all"]');
  await view.evaluate(() => document.querySelector(".fixture-row").scrollIntoView());
  await pause(150);
  assert.equal(requests, 3);
});

test("연장 승패 경기에서도 게시된 프리뷰만 열어 보여준다", testOptions, async t => {
  const preview = receipt.sealedRound.preview;
  const view = await usingApp(t, ({url}) => url.pathname === "/api/v1/fixtures/101"
    ? json({...detail, preview, market: {...detail.market, basis: "INCLUDING_OVERTIME"}}) : null);
  await view.waitText("#fixture-list", fixture.home.name);
  await view.click(".fixture-row");
  await view.waitText(".fixture-preview", "2022.08.01");
  assert.equal(await view.evaluate(() => document.querySelectorAll(".fixture-preview details").length), 1);
  assert.equal(await view.evaluate(() => document.querySelector(".fixture-preview details").open), true);
});

test("운영자 첫 화면에서 빅매치 예약, 더 보기와 종료 내역을 조회한다", testOptions, async t => {
  const record = {fixtureId: "91", leagueName: "NFL", homeName: "홈 A", awayName: "원정 B", window: "UPCOMING",
    startsAt: "2026-12-13T09:30:00Z", endsAt: "2026-12-13T10:30:00Z", publishedAt: null};
  let deny = false;
  const view = await usingApp(t, ({url}) => {
    if (url.pathname === "/api/v1/me") return json({memberId: "8", nickname: "운영자", isOperator: true});
    if (url.pathname !== "/api/v1/ops/big-matches") return;
    if (deny) return problem("OPERATOR_REQUIRED", 403);
    if (url.searchParams.get("ended") === "true") return json(pageOf([]));
    if (url.searchParams.get("cursor") === "next") return json(pageOf([{...record, fixtureId: "92", window: "ACTIVE", publishedAt: record.startsAt}]));
    return json({items: [record], nextCursor: "next"});
  }, undefined, 390, "/ops.html");
  await view.waitText("#reservations", "홈 A vs 원정 B");
  await view.waitText("#reservations", "라우팅 반영 대기");
  await view.click("#more-reservations");
  await view.waitText("#reservations", "경기 92");
  assert.equal(await view.evaluate(() => document.querySelectorAll("#reservations li").length), 2);
  await view.click('[data-ended="true"]');
  await view.waitText("#reservation-status", "종료된 예약이 없습니다.");
  assert.equal(await view.get("#reservations"), "");
  deny = true;
  await view.click("#refresh-reservations");
  await view.waitText("#access", "운영 권한");
  assert.equal(await view.evaluate(() => document.querySelector("#work").hidden), true);
});

test("운영자 빅매치 폼에서 5분 예약을 제출하고 5분 미만을 막는다", testOptions, async t => {
  const path = "/api/v1/ops/fixtures/101/big-match";
  const view = await usingApp(t, ({url, body}) => {
    if (url.pathname === "/api/v1/me") return json({memberId: "8", nickname: "운영자", isOperator: true, csrfToken: "token"});
    if (url.pathname === "/api/v1/ops/big-matches") return json(pageOf([]));
    if (url.pathname === path) return json({fixtureId: "101", ...JSON.parse(body)}, 202);
  }, undefined, 390, "/ops.html");
  await view.waitText("#reservation-status", "예정되거나 진행 중인 빅매치 예약이 없습니다");
  const submit = endsAt => view.evaluate(endsAt => {
    const form = document.querySelector("#reserve");
    form.elements.fixtureId.value = "101";
    form.elements.startsAt.value = "2026-12-13T15:00";
    form.elements.endsAt.value = endsAt;
    form.requestSubmit();
  }, endsAt);

  await submit("2026-12-13T15:04:59");
  await view.waitText("#feedback", "예약 구간은 5분 이상이어야 합니다");
  assert.equal(view.calls.some(call => call.method === "PUT"), false);
  await submit("2026-12-13T15:05");
  await view.waitText("#feedback", "빅매치 예약 반영을 확인했습니다");
  const write = view.calls.find(call => call.method === "PUT");
  assert.equal(write.url.pathname, path);
  assert.equal(write.csrf, "token");
  assert.deepEqual(JSON.parse(write.body), {startsAt: "2026-12-13T15:00:00+09:00", endsAt: "2026-12-13T15:05:00+09:00"});
});

test("경기를 선택하면 한국 시간 킥오프 전 두 시간이 들어가고 선택한 경기로 예약한다", testOptions, async t => {
  const game = {...fixture, fixtureId: "18446744073709551615", home: {name: "Los Angeles Clippers"},
    away: {name: "Minnesota Timberwolves"}, startsAt: "2026-12-14T15:30:00Z"};
  const path = "/api/v1/ops/fixtures/" + game.fixtureId + "/big-match";
  const view = await usingApp(t, ({url, body}) => {
    if (url.pathname === "/api/v1/me") return json({memberId: "8", nickname: "운영자", isOperator: true, csrfToken: "token"});
    if (url.pathname === "/api/v1/ops/big-matches") return json(pageOf([]));
    if (url.pathname === "/api/v1/fixtures" && url.searchParams.get("date") === "2026-12-15") {
      return json(url.searchParams.has("cursor") ? pageOf([game]) : {items: [], nextCursor: "next-game"});
    }
    if (url.pathname === path) return json({fixtureId: game.fixtureId, ...JSON.parse(body)}, 202);
  }, "2026-12-13T15:05:00Z", 390, "/ops.html");
  await view.waitText("#reservation-status", "예정되거나 진행 중인 빅매치 예약이 없습니다");
  await view.send("Emulation.setTimezoneOverride", {timezoneId: "America/Los_Angeles"});
  await view.evaluate(() => location.reload());
  await until(() => view.evaluate(() => document.querySelector('#reserve [name="fixtureDate"]')?.value === "2026-12-14"), "the KST date");
  await view.evaluate(() => {
    const date = document.querySelector('#reserve [name="fixtureDate"]');
    date.value = "2026-12-15";
    date.dispatchEvent(new Event("change", {bubbles: true}));
  });
  await view.waitText('#reserve [name="fixtureChoice"]', "00:30 · Los Angeles Clippers vs Minnesota Timberwolves");
  assert.deepEqual(await view.evaluate(id => {
    const form = document.querySelector("#reserve");
    const {fixtureChoice, fixtureId, startsAt, endsAt} = form.elements;
    fixtureChoice.value = id;
    fixtureChoice.dispatchEvent(new Event("change", {bubbles: true}));
    return [startsAt.value, endsAt.value, fixtureId.required, fixtureId.value];
  }, game.fixtureId), ["2026-12-14T22:30", "2026-12-15T00:30", false, game.fixtureId]);
  assert.equal(view.calls.some(call => call.method === "PUT"), false);

  for (const width of [390, 1120]) {
    await view.send("Emulation.setDeviceMetricsOverride", {width, height: 900, deviceScaleFactor: 1, mobile: width < 820});
    assert.equal(await view.evaluate(async () => {
      await document.fonts.ready;
      const form = document.querySelector("#reserve");
      form.scrollIntoView({block: "center", behavior: "instant"});
      return Array.from(form.querySelectorAll("input, select, button:not([hidden])")).every(control => {
        const bounds = control.getBoundingClientRect();
        return bounds.left >= 0 && bounds.right <= document.documentElement.clientWidth;
      });
    }), true);
    await saveScreenshot(view, `ops-big-match-${width}.png`);
  }
  await view.evaluate(() => document.querySelector("#reserve").requestSubmit());
  await view.waitText("#feedback", "빅매치 예약 반영을 확인했습니다");
  const write = view.calls.find(call => call.method === "PUT");
  assert.equal(write.url.pathname, path);
  assert.deepEqual(JSON.parse(write.body), {startsAt: "2026-12-14T22:30:00+09:00", endsAt: "2026-12-15T00:30:00+09:00"});
});

test("늦은 일정·ID 조회가 현재 경기 선택을 덮지 않고 지난 기본 시작 시각은 안내한다", testOptions, async t => {
  const earlierDate = Promise.withResolvers();
  const earlierLookup = Promise.withResolvers();
  t.after(() => { earlierDate.resolve(); earlierLookup.resolve(); });
  let dateSent = false, lookupSent = false;
  const view = await usingApp(t, async ({url}) => {
    if (url.pathname === "/api/v1/me") return json({memberId: "8", nickname: "운영자", isOperator: true});
    if (url.pathname === "/api/v1/ops/big-matches") return json(pageOf([]));
    if (url.pathname === "/api/v1/fixtures") {
      if (url.searchParams.get("date") === "2026-12-14") return json(pageOf([nextFixture]));
      await earlierDate.promise;
      dateSent = true;
      return json(pageOf([fixture]));
    }
    if (url.pathname === "/api/v1/fixtures/101") {
      await earlierLookup.promise;
      lookupSent = true;
      return json(detail);
    }
  }, undefined, 390, "/ops.html");
  await view.waitText("#reserve-schedule-status", "경기 목록을 불러오는 중");
  await until(() => view.calls.some(call => call.url.searchParams.get("date") === "2026-12-13"), "the old schedule request");
  await view.evaluate(() => {
    const form = document.querySelector("#reserve");
    const {fixtureDate, fixtureId} = form.elements;
    fixtureDate.value = "2026-12-14";
    fixtureDate.dispatchEvent(new Event("change", {bubbles: true}));
    fixtureId.value = "101";
    fixtureId.dispatchEvent(new Event("input", {bubbles: true}));
    document.querySelector("#find-reserve-fixture").click();
  });
  await view.waitText('#reserve [name="fixtureChoice"]', "Suwon FC");
  await until(() => view.calls.some(call => call.url.pathname === "/api/v1/fixtures/101"), "the old fixture lookup");
  await view.evaluate(() => {
    setTestTime("2026-12-14T09:00:00Z");
    const select = document.querySelector('#reserve [name="fixtureChoice"]');
    select.value = "201";
    select.dispatchEvent(new Event("change", {bubbles: true}));
  });
  await view.waitText("#reserve-fixture-status", "예약 시작 시각을 미래로 조정해 주세요");
  earlierLookup.resolve();
  earlierDate.resolve();
  await until(() => dateSent && lookupSent, "the stale responses");
  await view.evaluate(() => new Promise(resolve => setTimeout(resolve, 75)));
  assert.deepEqual(await view.evaluate(() => {
    const {fixtureChoice, fixtureId, startsAt, endsAt} = document.querySelector("#reserve").elements;
    return [fixtureChoice.value, fixtureId.value, startsAt.value, endsAt.value];
  }), ["201", "201", "2026-12-14T17:00", "2026-12-14T19:00"]);
  assert.match(await view.get("#reserve-fixture-status"), /Suwon FC/);
  await view.evaluate(() => {
    const start = document.querySelector('#reserve [name="startsAt"]');
    start.value = "2026-12-14T18:15";
    start.dispatchEvent(new Event("input", {bubbles: true}));
  });
  assert.doesNotMatch(await view.get("#reserve-fixture-status"), /미래로 조정/);
  assert.equal(view.calls.some(call => call.method === "PUT"), false);
});

test("직접 입력한 예약 시각은 일정 조회 실패와 경기 변경·해제 후에도 유지된다", testOptions, async t => {
  const undated = { ...fixture, fixtureId: "303", startsAt: null };
  const path = "/api/v1/ops/fixtures/303/big-match";
  const fields = () => {
    const {fixtureChoice, fixtureId, startsAt, endsAt} = document.querySelector("#reserve").elements;
    return [fixtureChoice.value, fixtureId.value, startsAt.value, endsAt.value];
  };
  const draft = ["2026-12-14T17:15", "2026-12-14T17:25"];
  const view = await usingApp(t, ({url, body}) => {
    if (url.pathname === "/api/v1/me") return json({memberId: "8", nickname: "운영자", isOperator: true, csrfToken: "token"});
    if (url.pathname === "/api/v1/ops/big-matches") return json(pageOf([]));
    if (url.pathname === "/api/v1/fixtures") {
      return url.searchParams.get("date") === "2026-12-14" ? json(pageOf([nextFixture, undated])) : problem("UNAVAILABLE", 503);
    }
    if (url.pathname === "/api/v1/fixtures/303") return json(undated);
    if (url.pathname === path) return json({fixtureId: "303", ...JSON.parse(body)}, 202);
  }, undefined, 390, "/ops.html");
  const change = (name, value, event = "change") => view.evaluate((name, value, event) => {
    const input = document.querySelector("#reserve").elements[name];
    input.value = value;
    input.dispatchEvent(new Event(event, {bubbles: true}));
  }, name, value, event);

  await view.waitText("#reserve-schedule-status", "경기 목록을 불러오지 못했습니다");
  await change("startsAt", draft[0], "input");
  await change("endsAt", draft[1], "input");
  assert.deepEqual(await view.evaluate(fields), ["", "", ...draft]);
  await view.evaluate(() => document.querySelector("#reserve").requestSubmit());
  await view.waitText("#feedback", "경기를 선택하거나 경기 ID를 입력해 주세요");
  assert.equal(view.calls.some(call => call.method === "PUT"), false);
  await change("fixtureDate", "2026-12-14");
  await view.waitText('[name="fixtureChoice"]', "Suwon FC");
  await change("fixtureChoice", "201");
  assert.deepEqual(await view.evaluate(fields), ["201", "201", ...draft]);
  await change("fixtureChoice", "303");
  await view.waitText("#reserve-fixture-status", "킥오프 미정");
  assert.deepEqual(await view.evaluate(fields), ["303", "303", ...draft]);
  await change("fixtureChoice", "");
  assert.deepEqual(await view.evaluate(fields), ["", "", ...draft]);
  await change("fixtureId", "303", "input");
  await view.click("#find-reserve-fixture");
  await view.waitText("#reserve-fixture-status", "킥오프 미정");
  await view.evaluate(() => document.querySelector("#reserve").requestSubmit());
  await view.waitText("#feedback", "빅매치 예약 반영을 확인했습니다");
  assert.deepEqual(await view.evaluate(fields), ["", "303", ...draft]);
  const write = view.calls.find(call => call.method === "PUT");
  assert.equal(write.url.pathname, path);
  assert.deepEqual(JSON.parse(write.body), {startsAt: draft[0] + ":00+09:00", endsAt: draft[1] + ":00+09:00"});
});

test("선택 입력인 경기 ID로 직접 찾고 킥오프 미정이면 시간을 입력할 수 있다", testOptions, async t => {
  const view = await usingApp(t, ({url}) => {
    if (url.pathname === "/api/v1/me") return json({memberId: "8", nickname: "운영자", isOperator: true});
    if (url.pathname === "/api/v1/ops/big-matches" || url.pathname === "/api/v1/fixtures") return json(pageOf([]));
    if (url.pathname === "/api/v1/fixtures/101") return json(detail);
    if (url.pathname === "/api/v1/fixtures/102") return json({...detail, fixtureId: "102", startsAt: null});
  }, undefined, 390, "/ops.html");
  await view.waitText("#reserve-schedule-status", "이 날짜에 등록된 경기가 없습니다");
  const find = id => view.evaluate(id => {
    const input = document.querySelector('#reserve [name="fixtureId"]');
    input.value = id;
    input.dispatchEvent(new Event("input", {bubbles: true}));
    document.querySelector("#find-reserve-fixture").click();
  }, id);
  await find("101");
  await view.waitText("#reserve-fixture-status", "Seoul E-Land vs Gwangju FC");
  assert.equal(await view.evaluate(() => document.querySelector('#reserve [name="startsAt"]').value), "2026-12-13T17:00");
  await find("102");
  await view.waitText("#reserve-fixture-status", "킥오프 미정. 예약 시각을 직접 입력해 주세요");
  assert.deepEqual(await view.evaluate(() => {
    const {startsAt, endsAt} = document.querySelector("#reserve").elements;
    return [startsAt.value, endsAt.value, startsAt.disabled, endsAt.disabled];
  }), ["", "", false, false]);
});


test("접수 대기와 종목·리그 필터가 함께 적용되고 다음 경기만 이어 붙는다", testOptions, async t => {
  const pending = Array.from({ length: 17 }, (_, i) => ({
    ...fixture, fixtureId: String(601 + i), leagueId: "3", home: { name: "접수 대기 팀 " + (i + 1) },
    startsAt: i < 6 ? "2026-12-13T10:00:00Z" : "2026-12-14T10:00:00Z",
    marketState: "WAITING", acceptingPredictions: false
  }));
  const games = [...pending.slice(0, 6),
    { ...fixture, fixtureId: "701", phase: "LIVE", marketState: "CLOSED", score: { homeGoals: 0, awayGoals: 0 } },
    { ...fixture, fixtureId: "702", phase: "FINISHED", marketState: "CLOSED", score: null },
    ...pending.slice(6), { ...pending[16], fixtureId: "703", leagueId: "1" }
  ];
  const view = await usingApp(t, ({ url }) => {
    if (url.pathname === "/api/v1/fixtures") return json(pageOf(games));
    if (url.pathname === "/api/v1/leagues") return json(pageOf([
      { leagueId: "1", name: "K리그1", sportCode: "soccer" },
      { leagueId: "3", name: "NBA", sportCode: "basketball" }
    ]));
  });
  await view.waitText("#fixture-list", "접수 대기 팀 1");
  await view.waitText('[data-fixture-id="601"] .fixture-metric-label', "시작");
  assert.equal(await view.evaluate(() => document.querySelector('[data-fixture-id="601"] time').dateTime),
    "2026-12-13T10:00:00Z");

  await view.click('[data-filter="live"]');
  await view.waitText('[data-fixture-id="701"] .fixture-metric-label', "스코어");
  await view.waitText('[data-fixture-id="701"] .fixture-time', "0–0");
  await view.click('[data-filter="finished"]');
  await view.waitText('[data-fixture-id="702"] .fixture-time', "확인 중");
  await view.click('[data-period="week"]');
  await view.waitText("#fixture-list", "확인 중");
  await view.click('[data-sport="basketball"]');
  await view.click('[data-league="3"]');
  await view.click('[data-filter="waiting"]');
  await view.waitText("#fixture-count", "5 / 17경기");

  await view.evaluate(() => { window.originalFixtureRow = document.querySelector(".fixture-row"); });
  await view.click("#expand-schedule");
  await view.waitText("#fixture-count", "15 / 17경기");
  assert.deepEqual(await view.evaluate(() => ({
    unchanged: window.originalFixtureRow === document.querySelector(".fixture-row"),
    focus: document.activeElement.dataset.fixtureId,
    headings: document.querySelectorAll(".fixture-day").length,
    league: document.querySelector('[data-league="3"]').getAttribute("aria-pressed")
  })), { unchanged: true, focus: "606", headings: 2, league: "true" });
  await view.click("#expand-schedule");
  await view.waitText("#fixture-count", "17경기");
  assert.equal(await view.evaluate(() => document.querySelector("#expand-schedule").hidden), true);
  assert.equal(await view.evaluate(() => document.querySelectorAll(".fixture-row").length), 17);
  assert.ok(await view.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth));
  await saveScreenshot(view, "frontend-schedule-mobile.png");
});

test("내 예측과 순위는 독립 주소에서 상세와 지급 상태를 표시한다", testOptions, async t => {
  const item = { ...receipt, homeTeamName: fixture.home.name, awayTeamName: fixture.away.name, stakePoints: "4" };
  const another = { ...item, predictionId: "902", homeTeamName: null, awayTeamName: null,
    status: "LOST", settlementStage: "SETTLED", settledPoints: "0" };
  const nextClaimAt = "2026-12-14T04:00:00Z";
  let granted = false;
  const view = await usingApp(t, ({ url, method }) => {
    if (url.pathname === "/api/v1/me") return json({ memberId: "42", nickname: "홈 팬", csrfToken: "browser-test" });
    if (url.pathname === "/api/v1/me/predictions") return json(url.searchParams.has("cursor")
      ? pageOf([another]) : { items: [item], nextCursor: "next-page" });
    if (url.pathname === "/api/v1/me/predictions/901") return integerReceipt(item);
    if (url.pathname === "/api/v1/me/wallet/replenishment") {
      if (method === "POST") {
        granted = true;
        return json({ state: "GRANTED", balance: "56", unsettledPoints: "4", nextClaimAt });
      }
      return json({ state: granted ? "COOLDOWN" : "ELIGIBLE", balance: granted ? "56" : "6", unsettledPoints: "4",
        nextClaimAt: granted ? nextClaimAt : null });
    }
    if (url.pathname === "/api/v1/leaderboard") return json({ asOf: "2026-12-13T03:59:00Z",
      items: Array.from({ length: 101 }, (_, i) => ({ rank: i + 1, nickname: "순위 회원 " + (i + 1), score: "1000" })) });
  }, undefined, 1280);
  await view.click('nav a[href="/my-predictions"]');
  await view.waitText("h1", "내 예측");
  assert.equal(await view.evaluate(() => location.pathname), "/my-predictions");
  await view.waitText("#available-points", "6P");
  await view.waitText("#unsettled-points", "4P");
  await view.waitText("#prediction-history", "정산 보류");
  await view.click("#prediction-history summary");
  await view.waitText(".receipt-content", "회차 마감 기록");
  await view.click("#more-predictions");
  await view.waitText("#prediction-history", "미적중");
  await view.waitText("#prediction-history li:nth-child(2) .prediction-name", "대진 미확인");
  await view.click("#claim-points");
  await view.waitText("#wallet-feedback", "50P를 받았습니다");
  await view.waitText("#available-points", "56P");
  await view.waitText("#grant-eligibility", "다시 받을 수 있는 시각");
  assert.equal(await view.evaluate(() => document.querySelector("#claim-points").getAttribute("aria-disabled")), "true");
  const posts = view.calls.filter(call => call.url.pathname.endsWith("/replenishment") && call.method === "POST");
  assert.deepEqual(posts.map(call => [call.csrf, call.body]), [["browser-test", ""]]);
  await saveScreenshot(view, "frontend-predictions-desktop.png");

  await view.click('nav a[href="/leaderboard"]');
  await view.waitText("#ranking-as-of", "KST");
  assert.equal(await view.evaluate(() => location.pathname), "/leaderboard");
  assert.equal(await view.evaluate(() => document.querySelectorAll("#ranking-rows tr").length), 100);
  assert.ok((await view.get("#ranking-rows tr:last-child")).includes("100위"));
  await saveScreenshot(view, "frontend-ranking-desktop.png");
  await view.send("Page.reload");
  await view.waitText("#ranking-as-of", "KST");
  await view.evaluate(() => { setTimeout(() => window.history.back(), 0); });
  await view.waitText("h1", "내 예측");
  await view.waitText("#available-points", "56P");
});

test("로그아웃 상태에서 내 예측 주소는 로그인 안내만 제공한다", testOptions, async t => {
  const view = await usingApp(t, undefined, undefined, 390, "/my-predictions");
  await view.waitText("#gate-message", "로그인하면 예측 내역");
  assert.equal(await view.evaluate(() => document.querySelector("#prediction-account").hidden), true);
  assert.equal(view.calls.filter(call => call.url.pathname.startsWith("/api/v1/me/")).length, 0);
  await view.click("#gate-login");
  await view.waitText("#login-feedback", "내 예측을 보려면 로그인해 주세요");
});

test("보류 검토 목록과 상세는 대진을 표시하고 팀이 비어 있는 경우를 처리한다", testOptions, async t => {
  const hold = { fixtureId: "2322", roundNo: 1, reviewId: "8", reviewKind: "RESULT", reason: "MISSING_SCORE",
    homeTeamName: "Los Angeles Lakers", awayTeamName: "Utah Jazz" };
  const missing = { ...hold, fixtureId: "2323", reviewId: null, homeTeamName: null };
  const view = await usingApp(t, ({ url }) => {
    if (url.pathname === "/api/v1/me") return json({ memberId: "42", nickname: "운영자", isOperator: true });
    if (url.pathname === "/api/v1/ops/holds") return json(pageOf([hold, missing]));
    if (url.pathname === "/api/v1/ops/holds/8") return json({ ...hold, step: "REVIEW", state: "OPEN",
      evidenceVersion: 1, evidence: { reason: "MISSING_SCORE" }, resolution: null });
  }, undefined, 390, "/ops.html#reviews");
  await view.waitText("#holds li:first-child strong", "Los Angeles Lakers vs Utah Jazz");
  await view.waitText("#holds li:first-child small", "1회차 · 점수 미확인");
  await view.waitText("#holds li:nth-child(2)", "홈 팀 미정 vs Utah Jazz");
  assert.doesNotMatch(await view.get("#holds"), /232[23]/);
  await view.click("#holds li:first-child button");
  await view.waitText("#review-state", "Los Angeles Lakers vs Utah Jazz");
  assert.doesNotMatch(await view.get("#review-state"), /경기 ID|2322/);
  assert.ok(await view.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth));
  await saveScreenshot(view, "ops-review-matchup-mobile.png");
});
