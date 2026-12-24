import { read } from "./api.js";
import { dateInKst, getSchedule, rangeError, rangeForPeriod, scheduleDate, untilNextKstDay, validDay } from "./schedule.js";

import {
  element, fixturePreview, matchupTitle, oddsFields, points, receiptDetail, receiptLabels, receiptSummary,
  recordTime, scoreText, sideLabels, teamName, time
} from "./fixture-view.js";

const byId = id => document.getElementById(id);
const formatKstDate = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul", month: "long", day: "numeric", weekday: "long"
});
const shownInitially = 5;
const scheduleBatchSize = 10;
const viewKey = "pickoff.home.view";
const savedView = readView();
const positiveStake = /^[1-9][0-9]{0,37}$/; // The writer stores point amounts as DECIMAL(38,0).
const phaseLabels = {
  LIVE: "경기 중", FINISHED: "종료", CANCELLED: "취소",
  POSTPONED: "연기", INTERRUPTED: "중단", DELAYED: "지연"
};
const marketLabels = {
  OPEN: "접수 중", WAITING: "접수 대기", CLOSED: "접수 마감", SUSPENDED: "접수 중단", ON_HOLD: "접수 보류"
};
const ledgerLabels = {
  SIGNUP: "가입 지급", STAKE: "예측 투입", RETURN: "정산 반환", REPLENISHMENT: "50P 지원"
};
const leagueLabels = {
  "잉글랜드 프리미어리그(EPL)": "프리미어리그", "스페인 라리가": "라리가", "독일 분데스리가": "분데스리가",
  "이탈리아 세리에 A": "세리에 A", "대한민국 K리그1": "K리그1", "UEFA 챔피언스리그(UCL)": "챔피언스리그"
};
const state = {
  range: null, fixtures: null, todayFixtures: null, featuredUnavailable: false, leagues: null, fixtureNames: new Map(),
  featured: null, selectedFixture: null,
  period: ["today", "week", "month"].includes(savedView.period) ? savedView.period : "today",
  customRange: restoredRange(savedView),
  sport: ["soccer", "basketball", "american_football", "hockey"].includes(savedView.sport) ? savedView.sport : "",
  league: validId(savedView.league) ? savedView.league : "",
  filter: ["all", "waiting", "open", "live", "finished"].includes(savedView.filter) ? savedView.filter : "all",
  shownMatches: Number.isSafeInteger(savedView.shownMatches) && savedView.shownMatches >= shownInitially
    ? savedView.shownMatches : shownInitially,
  member: null, wallet: null, picks: [], picksLoaded: null
};
const pendingPredictions = new Map();
const dialog = byId("info-dialog");
const dialogContent = byId("dialog-content");
let dialogRequest = 0;
let scheduleRequest = 0;
let date;
let todayRequest;
let calendarTimer;
const fixturePanel = byId("fixture-detail");
const fixtureMeta = byId("fixture-detail-meta");
const fixtureContent = byId("fixture-detail-content");
const stackedBoard = matchMedia("(max-width: 820px)");
let fixtureRequest = 0;
let selectionToCheck = null;
let fixtureTrigger = null;
let fixtureDeadline = 0;
let mountedFixture = null;
let memberRefresh = 0;

function readView() {
  try {
    return JSON.parse(sessionStorage.getItem(viewKey)) ?? {};
  } catch {
    return {};
  }
}

function saveView() {
  try {
    sessionStorage.setItem(viewKey, JSON.stringify({
      period: state.period, range: state.customRange, sport: state.sport, league: state.league, filter: state.filter,
      shownMatches: state.shownMatches, fixture: state.selectedFixture
    }));
  } catch {
    // Browsing works even when tab storage is unavailable.
  }
}

function validId(value) {
  return typeof value === "string" && /^[1-9][0-9]{0,19}$/.test(value);
}

function restoredRange(saved) {
  const range = saved.range ?? { fromDate: saved.day, toDate: saved.day };
  return rangeError(range.fromDate, range.toDate) ? null : range;
}

function replaceText(target, value) {
  target.replaceChildren(element("p", "side-message", value));
}

function replaceWithRetry(target, message, retry, focus = true) {
  const button = element("button", "text-button", "다시 시도");
  button.type = "button";
  button.addEventListener("click", retry);
  target.replaceChildren(element("p", "side-message", message), button);
  if (focus) button.focus({ preventScroll: true });
}

function retryButton(retry, retryAt, className = "text-button", label = "다시 시도") {
  const button = element("button", className, label);
  button.type = "button";
  button.addEventListener("click", () => {
    if (Date.now() >= retryAt) void retry();
  });
  function update() {
    const remaining = retryAt - Date.now();
    if (remaining <= 0) {
      button.removeAttribute("aria-disabled");
      button.textContent = label;
      return;
    }
    button.setAttribute("aria-disabled", "true");
    button.textContent = "잠시 후 " + label;
    setTimeout(() => {
      if (button.isConnected) update();
    }, Math.min(remaining, 2_147_483_647));
  }
  update();
  return button;
}

function leagueName(id) {
  const name = state.leagues?.get(id)?.name;
  if (!name) return "리그 미확인";
  return Object.hasOwn(leagueLabels, name) ? leagueLabels[name] : name;
}

function abbreviation(name) {
  const words = name.match(/[\p{L}\p{N}]+/gu) ?? [];
  const useful = words.filter(word => !/^(afc|fc|cf|sc)$/i.test(word));
  const initials = useful.length > 1
    ? useful.slice(0, 3).map(word => Array.from(word)[0]).join("")
    : Array.from(useful[0] ?? words[0] ?? "·").slice(0, 3).join("");
  return initials.toLocaleUpperCase("ko-KR");
}

const maxEmblemRequests = 2;
const maxEmblemRetries = 2;
const missingEmblemTtl = 30_000;
const emblemRequests = new Map();
const missingEmblems = new Map();
const emblemQueue = [];
const lazyEmblemIds = new WeakMap();
const emblemObserver = new IntersectionObserver(entries => {
  for (const { isIntersecting, target } of entries) {
    if (!isIntersecting) continue;
    emblemObserver.unobserve(target);
    const id = lazyEmblemIds.get(target);
    lazyEmblemIds.delete(target);
    if (id) requestEmblem(id, target);
  }
}, { rootMargin: "200px 0px" });
let activeEmblemRequests = 0;

function requestEmblem(id, badge) {
  if (!badge.isConnected || (missingEmblems.get(id) ?? 0) > Date.now()) return;
  const pending = emblemRequests.get(id);
  if (pending) {
    pending.badges.add(badge);
    return;
  }
  missingEmblems.delete(id);
  const request = { id, badges: new Set([badge]), retries: 0 };
  emblemRequests.set(id, request);
  queueEmblem(request);
}

function queueEmblem(request) {
  emblemQueue.push(request);
  startEmblemRequests();
}

function startEmblemRequests() {
  while (activeEmblemRequests < maxEmblemRequests && emblemQueue.length) {
    const request = emblemQueue.shift();
    for (const badge of request.badges) {
      if (!badge.isConnected) request.badges.delete(badge);
    }
    if (!request.badges.size) {
      emblemRequests.delete(request.id);
      continue;
    }
    ++activeEmblemRequests;
    void fetchEmblem(request).finally(() => {
      --activeEmblemRequests;
      startEmblemRequests();
    });
  }
}

function retryEmblem(request, retryAt) {
  const remaining = retryAt - Date.now();
  if (remaining > 0) {
    setTimeout(() => retryEmblem(request, retryAt), Math.min(Math.ceil(remaining), 2_147_483_647));
  } else {
    queueEmblem(request);
  }
}

async function fetchEmblem(request) {
  let png;
  let retryAt = 0;
  try {
    png = await read("/api/v1/teams/" + request.id + "/emblem", undefined, response => response.blob());
  } catch (error) {
    if (error.status === 503) retryAt = error.retryAt || Date.now() + 1_000;
    if (retryAt && request.retries < maxEmblemRetries) {
      ++request.retries;
      retryEmblem(request, retryAt);
      return;
    }
  }

  emblemRequests.delete(request.id);
  if (!png) {
    rememberMissingEmblem(request.id, retryAt);
    return;
  }
  for (const badge of request.badges) {
    if (badge.isConnected) void showEmblem(request.id, badge, png);
  }
}

function rememberMissingEmblem(id, retryAt = 0) {
  missingEmblems.set(id, Math.max(missingEmblems.get(id) ?? 0, Date.now() + missingEmblemTtl, retryAt));
}

async function showEmblem(id, badge, png) {
  const image = element("img");
  image.alt = "";
  image.width = image.height = 40;
  const url = URL.createObjectURL(png);
  try {
    image.src = url;
    await image.decode();
    if (badge.isConnected) {
      badge.replaceChildren(image);
      badge.classList.add("has-emblem");
    }
  } catch {
    rememberMissingEmblem(id);
  } finally {
    URL.revokeObjectURL(url);
  }
}

function crest(team, { lazy = false } = {}) {
  const badge = element("span", "crest", abbreviation(teamName(team)));
  badge.setAttribute("aria-hidden", "true");
  const id = String(team?.teamId ?? "");
  if (!/^[1-9][0-9]{0,19}$/.test(id)) return badge;
  if (lazy) {
    lazyEmblemIds.set(badge, id);
    emblemObserver.observe(badge);
  } else {
    queueMicrotask(() => requestEmblem(id, badge));
  }
  return badge;
}

function teamLabel(team) {
  const label = element("span", "team");
  const name = element("span", "team-name", teamName(team));
  name.title = name.textContent;
  label.append(crest(team, { lazy: true }), name);
  return label;
}

function isOpen(fixture) {
  return Boolean(fixture.acceptingPredictions && fixture.closesAt && Date.parse(fixture.closesAt) > Date.now());
}

function receiptFor(fixtureId, roundNo) {
  return state.picks.find(pick => pick.fixtureId === fixtureId && pick.roundNo === roundNo);
}

function statusLabel(fixture) {
  if (phaseLabels[fixture.phase]) return phaseLabels[fixture.phase];
  if (isOpen(fixture) && state.picks.some(pick => pick.fixtureId === fixture.fixtureId && pick.status === "OPEN")) {
    return "접수 완료";
  }
  if (fixture.acceptingPredictions && !isOpen(fixture)) return "접수 마감";
  return marketLabels[fixture.marketState] ?? "예정";
}

function fixtureMetric(fixture) {
  const metric = element("span", "fixture-time");
  const showScore = ["LIVE", "FINISHED", "INTERRUPTED", "CANCELLED"].includes(fixture.phase);
  if (showScore) {
    const score = scoreText(fixture.score)?.replace(" : ", "–");
    metric.append(element("span", "fixture-metric-label", "스코어"),
      element("strong", "", score ?? (fixture.phase === "CANCELLED" ? "없음" : "확인 중")));
  } else {
    const value = fixture.startsAt ? element("time", "", time(fixture.startsAt)) : element("strong", "", "미정");
    if (fixture.startsAt) value.dateTime = fixture.startsAt;
    metric.append(element("span", "fixture-metric-label", "시작"), value);
  }
  return metric;
}

function fixtureRow(fixture) {
  const row = element("button", "fixture-row");
  row.type = "button";
  row.dataset.fixtureId = fixture.fixtureId;
  row.setAttribute("aria-controls", "fixture-detail");
  row.setAttribute("aria-expanded", String(state.selectedFixture === fixture.fixtureId));
  const label = statusLabel(fixture);
  const status = element("span", "fixture-status", label);
  if (fixture.phase === "LIVE") status.classList.add("live");
  if (label === "접수 중") status.classList.add("open");
  if (label === "접수 완료") status.classList.add("picked");
  const chevron = element("span", "chevron");
  chevron.setAttribute("aria-hidden", "true");
  row.append(element("span", "fixture-league", leagueName(fixture.leagueId)), teamLabel(fixture.home),
    fixtureMetric(fixture), teamLabel(fixture.away), status, chevron);
  row.addEventListener("click", () => openFixture(fixture.fixtureId, row));
  return row;
}

function matchesFilter(fixture) {
  if (state.sport && state.leagues?.get(fixture.leagueId)?.sportCode !== state.sport) return false;
  if (state.league && fixture.leagueId !== state.league) return false;
  switch (state.filter) {
    case "waiting": return fixture.marketState === "WAITING";
    case "open": return isOpen(fixture);
    case "live": return fixture.phase === "LIVE";
    case "finished": return fixture.phase === "FINISHED" || fixture.phase === "CANCELLED";
    default: return true;
  }
}

function scheduleRows(fixtures, previousFixture) {
  if (state.range.fromDate === state.range.toDate) return fixtures.map(fixtureRow);
  const rows = [];
  let previousDay = previousFixture ? dateInKst(new Date(previousFixture.startsAt)) : null;
  for (const fixture of fixtures) {
    const day = dateInKst(new Date(fixture.startsAt));
    if (day !== previousDay) {
      rows.push(element("h3", "fixture-day", scheduleDate(day)));
      previousDay = day;
    }
    rows.push(fixtureRow(fixture));
  }
  return rows;
}

function emptySchedule() {
  const box = element("div", "empty-state");
  const hasFilters = Boolean(state.sport || state.league || state.filter !== "all");
  box.append(element("p", "", state.fixtures.length
    ? "선택한 조건에 맞는 경기가 없습니다." : "선택한 기간에 경기가 없습니다."));
  if (hasFilters) {
    const reset = element("button", "text-button", "필터 초기화");
    reset.type = "button";
    reset.addEventListener("click", () => {
      state.filter = "all";
      state.league = "";
      state.sport = "";
      renderLeagueOptions();
      applyFilters();
      byId("fixture-filter").querySelector('[data-filter="all"]').focus();
    });
    box.append(reset);
  }
  if (!state.customRange && state.period === "today") {
    const week = element("button", "text-button", "주간 일정 보기");
    week.type = "button";
    week.addEventListener("click", openWeeklySchedule);
    box.append(week);
  }
  return box;
}

function renderList() {
  if (state.fixtures == null) return;
  emblemObserver.disconnect();
  if (state.sport && state.leagues === null) {
    byId("fixture-count").textContent = "";
    byId("expand-schedule").hidden = true;
    replaceText(byId("fixture-list"), byId("league-feedback").hidden ? "종목별 일정을 불러오는 중입니다." : "리그 목록을 다시 불러와 주세요.");
    return;
  }
  const rows = state.fixtures.filter(matchesFilter);
  if (selectionToCheck !== null) {
    const checkCurrent = selectionToCheck === fixtureRequest;
    selectionToCheck = null;
    if (checkCurrent && state.selectedFixture && !rows.some(row => row.fixtureId === state.selectedFixture)) {
      closeFixture({ restoreFocus: false });
    }
  }
  const visible = rows.slice(0, state.shownMatches);
  const list = byId("fixture-list");
  const focused = document.activeElement;
  const focusedId = list.contains(focused) ? focused.dataset.fixtureId : null;
  const nodes = visible.length ? scheduleRows(visible) : [emptySchedule()];
  list.replaceChildren(...nodes);
  if (!fixturePanel.hidden) placeFixturePanel();
  if (fixturePanel.contains(focused) && document.activeElement !== focused) focused.focus({ preventScroll: true });
  else if (focusedId) nodes.find(node => node.dataset.fixtureId === focusedId)?.focus({ preventScroll: true });
  updateScheduleCount(visible.length, rows.length);
}

function updateScheduleCount(visible, total) {
  byId("fixture-count").textContent = visible < total ? visible + " / " + total + "경기" : total + "경기";
  byId("expand-schedule").hidden = visible >= total;
}

function showMoreMatches() {
  if (!state.fixtures) return;
  const rows = state.fixtures.filter(matchesFilter);
  const start = state.shownMatches;
  if (start >= rows.length) return;
  const end = Math.min(start + scheduleBatchSize, rows.length);
  const nodes = scheduleRows(rows.slice(start, end), rows[start - 1]);
  byId("fixture-list").append(...nodes);
  if (!fixturePanel.hidden) placeFixturePanel();
  state.shownMatches = end;
  saveView();
  updateScheduleCount(end, rows.length);
  nodes.find(node => node.matches(".fixture-row"))?.focus({ preventScroll: true });
}

function renderFeatured() {
  const title = byId("featured-title");
  const context = byId("featured-context");
  const cutoff = byId("featured-cutoff");
  const action = byId("featured-open");
  const logos = byId("featured-crests");
  const section = byId("featured");
  const fixture = state.featured;
  const hockey = state.leagues?.get(fixture?.leagueId)?.sportCode === "hockey";
  const accepting = fixture && isOpen(fixture);
  const pending = state.todayFixtures == null && !state.featuredUnavailable;
  action.setAttribute("aria-expanded", String(fixture != null && state.selectedFixture === fixture.fixtureId));
  section.setAttribute("aria-busy", String(pending));
  section.classList.toggle("featured-empty", !fixture && !pending);
  section.classList.toggle("featured-hockey", hockey);
  byId("featured-schedule").hidden = Boolean(fixture || pending);
  if (!fixture) {
    title.textContent = pending ? "경기 일정 확인 중"
      : state.featuredUnavailable ? "오늘 경기 일정을 불러올 수 없습니다."
        : state.todayFixtures.length ? "오늘 접수 중인 경기가 없습니다." : "오늘 예정된 경기가 없습니다.";
    context.textContent = "";
    cutoff.textContent = "";
    action.hidden = true;
    logos.replaceChildren();
    return;
  }
  title.replaceChildren(
    document.createTextNode(teamName(fixture.home) + " "),
    element("span", "versus", "vs"),
    document.createElement("br"),
    document.createTextNode(teamName(fixture.away))
  );
  context.textContent = leagueName(fixture.leagueId) + "  ·  " + time(fixture.startsAt) + " 경기 시작";
  cutoff.textContent = accepting ? time(fixture.closesAt) + " 접수 마감" : statusLabel(fixture);
  action.firstChild.textContent = accepting ? "승부 예측" : "경기 정보";
  action.hidden = false;
  logos.replaceChildren(crest(fixture.home), crest(fixture.away));
}

function rememberFixtures(fixtures) {
  for (const fixture of fixtures) {
    state.fixtureNames.set(fixture.fixtureId, { home: fixture.home?.name, away: fixture.away?.name });
  }
}

function loadToday() {
  if (todayRequest) return todayRequest;
  const day = date;
  const request = getSchedule(rangeForPeriod("today", day), () => date === day);
  todayRequest = request;
  void updateFeatured(request);
  return request;
}

async function updateFeatured(request) {
  try {
    const fixtures = await request;
    if (request !== todayRequest) return;
    state.todayFixtures = fixtures;
    state.featuredUnavailable = false;
    rememberFixtures(fixtures);
    const open = fixtures.filter(isOpen);
    const featured = open.find(fixture => fixture.fixtureId === state.featured?.fixtureId);
    state.featured = featured ?? open[Math.floor(Math.random() * open.length)] ?? null;
    renderFeatured();
    renderAccount();
  } catch {
    if (request !== todayRequest || state.todayFixtures != null) return;
    state.featuredUnavailable = true;
    renderFeatured();
  } finally {
    if (request === todayRequest) todayRequest = null;
  }
}

function renderLeagueOptions() {
  const group = byId("league-filter");
  const entries = [...(state.leagues?.values() ?? [])].filter(league => !state.sport || league.sportCode === state.sport);
  group.replaceChildren(...[["", "전체 리그"], ...entries.map(league => [league.leagueId, leagueName(league.leagueId)])]
    .map(([id, name]) => {
      const button = element("button", "", name);
      button.type = "button";
      button.dataset.league = id;
      button.setAttribute("aria-pressed", String(state.league === id));
      return button;
    }));
}

async function loadLeagues() {
  const group = byId("league-filter");
  const feedback = byId("league-feedback");
  const status = byId("league-status");
  const retry = byId("retry-leagues");
  const restoreFocus = document.activeElement === retry;
  let succeeded = false;
  group.setAttribute("aria-busy", "true");
  retry.disabled = true;
  if (!feedback.hidden) status.textContent = "리그 목록을 불러오는 중입니다.";
  try {
    const result = await read("/api/v1/leagues");
    state.leagues = new Map(result.items.map(league => [league.leagueId, league]));
    const selected = state.leagues.get(state.league);
    if (state.league && (!selected || (state.sport && selected.sportCode !== state.sport))) {
      state.league = "";
      saveView();
    }
    renderLeagueOptions();
    feedback.hidden = true;
    status.textContent = "";
    if (state.todayFixtures != null) renderFeatured();
    renderList();
    succeeded = true;
  } catch {
    feedback.hidden = false;
    status.textContent = "리그 목록을 불러올 수 없습니다.";
    renderList();
  } finally {
    group.removeAttribute("aria-busy");
    retry.disabled = false;
    if (restoreFocus && document.activeElement === document.body) (succeeded ? group.querySelector("button") : retry).focus();
  }
}

async function loadSchedule(range) {
  const revision = ++scheduleRequest;
  const isCurrent = () => revision === scheduleRequest;
  const { fromDate, toDate } = range;
  const list = byId("fixture-list");
  state.range = range;
  state.fixtures = null;

  byId("fixture-range").textContent = fromDate === toDate
    ? scheduleDate(fromDate)
    : scheduleDate(fromDate) + " ~ " + scheduleDate(toDate);
  byId("fixture-count").textContent = "";
  byId("expand-schedule").hidden = true;
  list.setAttribute("aria-busy", "true");
  emblemObserver.disconnect();
  list.replaceChildren(element("p", "empty-state", "일정을 불러오는 중입니다."));
  if (!fixturePanel.hidden) placeFixturePanel();

  const request = fromDate === date && toDate === date ? loadToday() : getSchedule(range, isCurrent);
  try {
    const fixtures = await request;
    if (!isCurrent()) return;
    state.fixtures = fixtures;
    rememberFixtures(fixtures);
    renderList();
    renderAccount();
  } catch (error) {
    if (!isCurrent()) return;
    const note = element("div", "empty-state");
    const message = element("p", "", "경기 일정을 불러올 수 없습니다.");
    message.setAttribute("role", "status");
    note.append(message, retryButton(() => loadSchedule(range), error.retryAt ?? 0));
    list.replaceChildren(note);
  } finally {
    if (isCurrent()) list.setAttribute("aria-busy", "false");
  }
}

function fixtureTitle(receipt) {
  const cached = state.fixtureNames.get(receipt.fixtureId);
  return matchupTitle(receipt.homeTeamName ?? cached?.home, receipt.awayTeamName ?? cached?.away);
}

function pickRow(pick) {
  const row = element("button", "pick-row");
  row.type = "button";
  const text = element("span");
  text.append(element("strong", "", fixtureTitle(pick)), element("small", "",
    (sideLabels[pick.side] ?? "선택 결과") + " · " + (receiptLabels[pick.status] ?? "예측")));
  row.append(text, element("b", "", points(pick.settledPoints ?? pick.stakePoints)));
  row.addEventListener("click", () => showReceipt(pick, row));
  return row;
}

function renderAccount() {
  const account = byId("account");
  byId("pick-login").hidden = Boolean(state.member);
  byId("member-actions").hidden = !state.member;
  byId("operator-link").hidden = state.member?.isOperator !== true;
  if (!state.member) {
    if (!account.querySelector(".login")) {
      const login = loginButton("login", "로그인");
      account.replaceChildren(login);
      replaceText(byId("pick-list"), "로그인하면 예측과 보유 포인트를 확인할 수 있습니다.");
    }
    byId("wallet").hidden = true;
    byId("all-picks").hidden = true;
    return;
  }
  const nickname = element("span", "nickname", state.member.nickname);
  nickname.title = state.member.nickname;
  const balanceText = state.wallet ? points(state.wallet.balance) : "내 포인트";
  const balance = element("a", "account-balance");
  balance.href = "/my-predictions";
  balance.title = balanceText;
  balance.append(element("span", "", balanceText));
  account.replaceChildren(balance, nickname);
  byId("wallet").hidden = !state.wallet;
  byId("wallet-value").textContent = state.wallet ? points(state.wallet.balance) : "";
  byId("all-picks").hidden = state.picks.length <= 3;
  const list = byId("pick-list");
  if (state.picks.length) {
    list.replaceChildren(...state.picks.slice(0, 3).map(pickRow));
  } else if (state.picksLoaded === null) {
    replaceText(list, "내 예측을 불러오는 중입니다.");
  } else {
    replaceText(list, state.picksLoaded ? "아직 접수한 예측이 없습니다." : "내 예측을 불러올 수 없습니다.");
  }
}

async function refreshMemberData() {
  if (!state.member) return;
  const revision = ++memberRefresh;
  const [wallet, picks] = await Promise.allSettled([
    read("/api/v1/me/wallet", { cache: "no-store" }),
    read("/api/v1/me/predictions?limit=30", { cache: "no-store" })
  ]);
  if (revision !== memberRefresh) return;
  if ([wallet, picks].some(result => result.status === "rejected" && result.reason?.status === 401)) {
    clearMember();
    byId("member-status").textContent = "로그인이 만료되었습니다. 다시 로그인해 주세요.";
    return;
  }
  state.wallet = wallet.status === "fulfilled" ? wallet.value : null;
  state.picksLoaded = picks.status === "fulfilled";
  state.picks = state.picksLoaded ? picks.value.items : state.picks;
  renderAccount();
  renderList();
}

async function loadMember() {
  try {
    const profile = await read("/api/v1/me", { cache: "no-store" });
    if (state.member && profile.memberId !== state.member.memberId) clearMember();
    if (state.member) Object.assign(state.member, profile);
    else state.member = profile;
    renderAccount();
    await refreshMemberData();
  } catch (error) {
    if (error.status === 401) clearMember();
    else {
      byId("operator-link").hidden = true;
      replaceWithRetry(byId("pick-list"), "로그인 정보를 확인할 수 없습니다.", loadMember, false);
    }
  }
}

function clearMember() {
  ++memberRefresh;
  pendingPredictions.clear();
  state.member = null;
  state.wallet = null;
  state.picks = [];
  state.picksLoaded = null;
  renderAccount();
  renderList();
}

async function signOut(event) {
  const button = event.currentTarget;
  if (!state.member || button.disabled) return;
  button.disabled = true;
  const status = byId("member-status");
  status.textContent = "";
  try {
    await read("/api/v1/auth/logout", { method: "POST", headers: { "X-CSRF-Token": state.member.csrfToken } });
    clearMember();
    status.textContent = "로그아웃했습니다.";
    byId("pick-login").focus({ preventScroll: true });
    if (state.selectedFixture) void openFixture(state.selectedFixture, fixtureTrigger, { reveal: false });
  } catch {
    status.textContent = "로그아웃할 수 없습니다. 잠시 후 다시 시도해 주세요.";
  } finally {
    button.disabled = false;
  }
}

function openDialog(title) {
  const revision = ++dialogRequest;
  const back = byId("dialog-back");
  back.hidden = true;
  back.onclick = null;
  byId("dialog-title").textContent = title;
  replaceText(dialogContent, "불러오는 중입니다.");
  if (!dialog.open) dialog.showModal();
  dialog.scrollTop = 0;
  return () => dialog.open && dialogRequest === revision;
}

function showLogin(message = "") {
  const login = byId("login-dialog");
  const notice = byId("login-feedback");
  if (dialog.open) dialog.close();
  notice.textContent = message;
  notice.hidden = !message;
  if (!login.open) login.showModal();
}

function restoreLoginOutcome() {
  const url = new URL(location.href);
  const result = url.searchParams.get("login");
  const messages = {
    required: "내 예측을 보려면 로그인해 주세요.",
    cancelled: "로그인이 취소되었습니다. 로그인 방법을 다시 선택할 수 있습니다.",
    expired: "로그인 요청이 만료됐습니다. 다시 로그인해 주세요.",
    retry: "지금 로그인할 수 없습니다. 잠시 후 다시 시도해 주세요.",
    unavailable: "이 로그인 방법은 현재 제공하지 않습니다.",
    failed: "로그인을 완료하지 못했습니다. 로그인 방법을 다시 선택해 주세요."
  };
  if (!Object.hasOwn(messages, result)) return;
  url.searchParams.delete("login");
  history.replaceState(history.state, "", url);
  showLogin(messages[result]);
}

function detailTeam(team, side) {
  const node = element("div", "detail-team");
  node.append(element("small", "", side), crest(team), element("strong", "", teamName(team)));
  return node;
}

function fixtureHeading(detail, accepting) {
  const kickoff = element("time", "", "경기 시작 시각 미정");
  if (detail.startsAt) {
    kickoff.dateTime = detail.startsAt;
    kickoff.textContent = scheduleDate(new Date(detail.startsAt)) + " " + time(detail.startsAt) + " KST";
  }
  const stateLabel = detail.market.state === "OPEN" && !accepting ? "접수 마감" : marketLabels[detail.market.state];
  const status = accepting ? "접수 마감 " + time(detail.market.closesAt)
    : phaseLabels[detail.phase] ?? stateLabel ?? "예정";
  const teams = element("div", "detail-teams");
  const resultScore = detail.result?.decision === "FINAL"
    ? { homeGoals: detail.result.scoreHome, awayGoals: detail.result.scoreAway } : detail.score;
  teams.append(detailTeam(detail.home, "홈"), element("span", "detail-score", scoreText(resultScore) ?? "vs"),
    detailTeam(detail.away, "원정"));
  fixtureMeta.replaceChildren(kickoff, element("span", "fixture-detail-status", status));
  return teams;
}

function loginButton(style, label) {
  const button = element("button", style, label);
  button.type = "button";
  button.dataset.openLogin = "";
  button.setAttribute("aria-haspopup", "dialog");
  return button;
}

function showReceipt(pick, trigger) {
  const historyView = trigger.closest(".dialog-history");
  const title = byId("dialog-title");
  let target = dialogContent;
  let active;
  if (historyView && dialog.open) {
    const previousTitle = title.textContent;
    const previousOffset = dialog.scrollTop;
    const revision = ++dialogRequest;
    const back = byId("dialog-back");
    const receiptView = element("div");
    target = receiptView;
    active = () => dialog.open && dialogRequest === revision;
    historyView.hidden = true;
    dialogContent.append(receiptView);
    title.textContent = "예측 내역";
    back.hidden = false;
    back.onclick = () => {
      ++dialogRequest;
      receiptView.remove();
      historyView.hidden = false;
      title.textContent = previousTitle;
      back.hidden = true;
      back.onclick = null;
      dialog.scrollTop = previousOffset;
      trigger.focus({ preventScroll: true });
    };
    dialog.scrollTop = 0;
    back.focus({ preventScroll: true });
  } else {
    active = openDialog("예측 내역");
  }

  async function loadReceipt() {
    replaceText(target, "불러오는 중입니다.");
    try {
      const receipt = await read("/api/v1/me/predictions/" + encodeURIComponent(pick.predictionId), { cache: "no-store" });
      if (!active()) return;
      target.replaceChildren(receiptDetail(receipt, fixtureTitle(receipt)));
    } catch (error) {
      if (!active()) return;
      if (error.status === 404) replaceText(target, "해당 예측의 내역을 찾을 수 없습니다.");
      else if (error.status === 401) {
        clearMember();
        target.replaceChildren(element("p", "side-message", "로그인이 만료됐습니다. 다시 로그인해 주세요."),
          loginButton("button", "로그인"));
      } else replaceWithRetry(target, "예측 내역을 불러올 수 없습니다.", loadReceipt);
    }
  }

  void loadReceipt();
}

function pagedList(target, { resource, renderRow, active, empty, params = {}, memberOnly = false }) {
  const rows = element("ul", "paged-rows");
  const message = element("p", "paged-message");
  message.setAttribute("role", "status");
  const more = element("button", "text-button paged-more", "더 보기");
  more.type = "button";
  more.hidden = true;
  target.replaceChildren(rows, message, more);
  let cursor = null;
  let pending = false;
  const onScreen = () => target.isConnected && active();

  async function loadPage() {
    if (pending || !onScreen()) return;
    pending = true;
    more.setAttribute("aria-disabled", "true");
    message.textContent = "불러오는 중입니다.";
    const query = new URLSearchParams({ limit: "20", ...params });
    if (cursor) query.set("cursor", cursor);
    try {
      const page = await read(resource + "?" + query, memberOnly ? { cache: "no-store" } : undefined);
      if (!onScreen()) return;
      if (page.nextCursor && page.nextCursor === cursor) throw new Error("Repeated cursor");
      const entries = page.items.map(data => {
        const entry = element("li");
        entry.append(renderRow(data));
        return entry;
      });
      rows.append(...entries);
      cursor = page.nextCursor;
      message.textContent = rows.children.length ? "" : empty;
      more.textContent = "더 보기";
      const focusedMore = document.activeElement === more;
      more.hidden = !cursor;
      if (focusedMore && !cursor && entries.length) {
        entries[0].tabIndex = -1;
        entries[0].focus({ preventScroll: true });
      }
    } catch (error) {
      if (!onScreen()) return;
      if (error.status === 401 && memberOnly) {
        clearMember();
        message.textContent = "다시 로그인해 주세요.";
        more.hidden = true;
        target.append(loginButton("button", "로그인"));
      } else {
        message.textContent = error.code === "PREDICTIONS_PRIVATE"
          ? "실제 경기 시작 또는 경기 종결이 확인되면 공개됩니다."
          : "내역을 불러올 수 없습니다.";
        more.hidden = false;
        more.textContent = error.code === "PREDICTIONS_PRIVATE" ? "다시 확인" : "다시 시도";
      }
    } finally {
      pending = false;
      more.removeAttribute("aria-disabled");
    }
  }

  more.addEventListener("click", loadPage);
  void loadPage();
}

function openHistory(title, resource, renderRow, empty) {
  openDialog(title);
  const pane = element("div", "dialog-history");
  dialogContent.replaceChildren(pane);
  pagedList(pane, { resource, active: () => dialog.open, memberOnly: true, renderRow, empty });
}

function ledgerRow(entry) {
  const row = element("div", "ledger-row");
  const description = element("span", "ledger-entry");
  description.append(element("strong", "", ledgerLabels[entry.kind] ?? entry.kind), recordTime(entry.createdAt));
  if (entry.predictionId) {
    const receipt = element("button", "text-button", "관련 예측");
    receipt.type = "button";
    receipt.addEventListener("click", () => showReceipt({ predictionId: entry.predictionId }, receipt));
    description.append(receipt);
  }
  const prefix = BigInt(entry.deltaPoints) > 0n ? "+" : "";
  row.append(description, element("strong", "ledger-points", prefix + points(entry.deltaPoints)));
  return row;
}

function openLedger() {
  openHistory("포인트 내역", "/api/v1/me/ledger", ledgerRow, "표시할 포인트 내역이 없습니다.");
}

function openNickname() {
  const member = state.member;
  if (!member) return;
  const active = openDialog("닉네임 수정");
  const form = element("form", "nickname-form");
  const label = element("label", "", "닉네임");
  const value = element("input");
  value.id = "nickname-input";
  value.name = "nickname";
  value.autocomplete = "nickname";
  value.maxLength = 80; // Forty Unicode code points can occupy eighty UTF-16 units.
  value.value = member.nickname;
  label.htmlFor = value.id;
  const status = element("p", "side-message");
  status.id = "nickname-status";
  status.setAttribute("role", "status");
  value.setAttribute("aria-describedby", status.id);
  const actions = element("div", "nickname-actions");
  const save = element("button", "button", "저장");
  save.type = "submit";
  const reset = element("button", "text-button", "기본 닉네임으로 복원");
  reset.type = "button";
  actions.append(save, reset);
  form.append(label, value, status, actions);
  dialogContent.replaceChildren(form);
  value.focus({ preventScroll: true });

  async function update(nickname) {
    if (save.disabled || member !== state.member) return;
    const count = nickname == null ? 0 : Array.from(nickname).length;
    if (nickname != null && (count < 1 || count > 40)) {
      status.textContent = "닉네임을 1자 이상 40자 이하로 입력해 주세요.";
      value.focus();
      return;
    }
    value.readOnly = true;
    save.disabled = true;
    reset.disabled = true;
    status.textContent = "저장 중입니다.";
    try {
      const profile = await read("/api/v1/me", {
        method: "PATCH", headers: { "Content-Type": "application/json", "X-CSRF-Token": member.csrfToken },
        body: JSON.stringify({ nickname })
      });
      if (member !== state.member) return;
      member.nickname = profile.nickname;
      renderAccount();
      if (active()) {
        value.value = profile.nickname;
        status.textContent = nickname == null ? "기본 닉네임으로 복원했습니다." : "닉네임을 저장했습니다.";
      }
    } catch (error) {
      if (active()) {
        status.textContent = error.status === 422 ? "닉네임 길이와 문자를 확인해 주세요."
          : error.status === 401 ? "로그인이 만료됐습니다. 다시 로그인해 주세요." : "닉네임을 저장하지 못했습니다.";
        if (error.status === 401 && member === state.member) {
          clearMember();
          actions.replaceChildren(loginButton("button", "로그인"));
        }
      }
    } finally {
      value.readOnly = false;
      save.disabled = false;
      reset.disabled = false;
    }
  }

  form.addEventListener("submit", event => {
    event.preventDefault();
    void update(value.value.trim());
  });
  reset.addEventListener("click", () => update(null));
}

function fanPickSection(detail, active) {
  const section = element("details", "fan-picks");
  const summary = element("summary", "", "팬 예측");
  const content = element("div");
  section.append(summary, content);
  section.addEventListener("toggle", () => {
    if (!section.open || content.hasChildNodes()) return;
    pagedList(content, {
      resource: "/api/v1/fixtures/" + encodeURIComponent(detail.fixtureId) + "/predictions",
      params: { roundNo: detail.market.roundNo }, active,
      renderRow: pick => {
        const row = element("div", "fan-pick-row");
        const name = element("span", "fan-pick-name");
        name.append(element("strong", "", pick.nickname), element("small", "", sideLabels[pick.side] ?? "예측"));
        row.append(name, element("strong", "fan-pick-stake", points(pick.stakePoints)));
        return row;
      },
      empty: "이 회차에 접수된 팬 예측이 없습니다."
    });
  });
  return section;
}

function projectedPoints(stake, odds) {
  if (!positiveStake.test(stake) || !odds) return "—";
  const [whole, fraction = ""] = odds.split(".");
  const payout = BigInt(stake) * BigInt(whole + fraction) / (10n ** BigInt(fraction.length));
  return points(payout);
}

function normalizedStake(input) {
  const value = input.trim().normalize("NFKC").replace(/\s*[pP]$/, "");
  if (!/^(?:[0-9]+|[1-9][0-9]{0,2}(?:,[0-9]{3})+)$/.test(value)) return "";
  const digits = value.replaceAll(",", "").replace(/^0+/, "");
  return positiveStake.test(digits) ? digits : "";
}

function acceptingPredictions(detail) {
  return detail.market.state === "OPEN" && Date.parse(detail.market.closesAt) > Date.now();
}

function visiblePrediction(command) {
  return mountedFixture?.detail.fixtureId === command.fixtureId && mountedFixture.isActive();
}

function refreshPredictionPanel(command, receipt) {
  if (!visiblePrediction(command)) return;
  const { detail, isActive } = mountedFixture;
  const focused = fixturePanel.contains(document.activeElement);
  const sameRound = receipt?.roundNo === detail.market.roundNo;
  renderFixture(detail, isActive, sameRound ? receipt : undefined);
  if (receipt && !sameRound) {
    const notice = element("p", "fixture-message", receipt.roundNo + "회차 예측 접수를 확인했습니다.");
    notice.setAttribute("role", "status");
    fixtureContent.prepend(notice);
  }
  if (focused) (byId("retry-prediction") ?? fixturePanel).focus({ preventScroll: true });
}

function predictionRetry(command) {
  const section = element("div", "prediction-retry");
  const message = element("p", "fixture-message", command.sending ? "예측 접수를 확인하는 중입니다."
    : "접수 결과를 확인하지 못했습니다. 처음 제출한 회차와 포인트로 확인합니다.");
  message.setAttribute("role", "status");
  section.append(message);
  if (!command.sending) {
    const retry = retryButton(() => sendPrediction(command), command.retryAt, "button", "같은 내용으로 다시 확인");
    retry.id = "retry-prediction";
    section.append(retry);
  }
  return section;
}

async function sendPrediction(command, onRejected) {
  const { fixtureId, member, body } = command;
  if (command.sending || Date.now() < command.retryAt || member !== state.member) return;
  pendingPredictions.set(fixtureId, command);
  command.sending = true;
  if (!onRejected) refreshPredictionPanel(command);
  let receipt;
  try {
    receipt = await read("/api/v1/fixtures/" + encodeURIComponent(fixtureId) + "/prediction", {
      method: "PUT", headers: { "Content-Type": "application/json", "X-CSRF-Token": member.csrfToken }, body
    });
  } catch (error) {
    command.sending = false;
    if (member !== state.member) return;
    if (!error.status || error.status >= 500) {
      command.retryAt = error.retryAt ?? 0;
      refreshPredictionPanel(command);
      return;
    }
    pendingPredictions.delete(fixtureId);
    if (error.status === 401) {
      clearMember();
      if (state.selectedFixture) {
        void openFixture(state.selectedFixture, fixtureTrigger,
          { notice: "로그인이 만료되었습니다. 다시 로그인해 주세요.", reveal: false });
      }
    } else if (!(await onRejected?.(error)) && visiblePrediction(command)) {
      void refreshMemberData();
      void openFixture(fixtureId, fixtureTrigger,
        { notice: "접수할 수 없습니다. 최신 경기 정보와 보유 포인트를 확인해 주세요.", reveal: false });
    }
    return;
  }
  command.sending = false;
  if (member !== state.member) return;
  pendingPredictions.delete(fixtureId);
  refreshPredictionPanel(command, receipt);
  await refreshMemberData();
}

function predictionForm(detail, isActive) {
  const form = element("form", "prediction-form");
  form.noValidate = true;
  const odds = oddsFields(detail.market, true);
  const stakeBox = element("div", "stake-box");
  const heading = element("div", "stake-heading");
  const label = element("label", "", "예측 포인트");
  const balanceLabel = element("span");
  label.htmlFor = "prediction-stake";
  heading.append(label, balanceLabel);

  const field = element("div", "stake-field");
  const amount = element("input", "stake-input");
  amount.id = "prediction-stake";
  amount.inputMode = "numeric";
  amount.maxLength = 52; // Digits, thousands separators and an optional P suffix.
  amount.placeholder = "0";
  amount.required = true;
  const unit = element("span", "", "P");
  unit.setAttribute("aria-hidden", "true");
  const stakeError = element("p", "feedback stake-error");
  stakeError.id = "prediction-stake-error";
  stakeError.setAttribute("aria-live", "polite");
  amount.setAttribute("aria-describedby", stakeError.id);
  field.append(amount, unit);

  const shortcuts = element("div", "stake-shortcuts");
  shortcuts.setAttribute("role", "group");
  shortcuts.setAttribute("aria-label", "예측 포인트 빠른 선택");
  for (const [value, title] of [["100", "100P"], ["300", "300P"], ["500", "500P"], ["all", "전액"]]) {
    const button = element("button", "", title);
    button.type = "button";
    button.dataset.stake = value;
    button.setAttribute("aria-pressed", "false");
    button.addEventListener("click", () => {
      amount.value = value === "all" ? state.wallet?.balance ?? "" : value;
      updateEstimate(button);
    });
    shortcuts.append(button);
  }
  stakeBox.append(heading, field, stakeError, shortcuts);

  const estimate = element("div", "prediction-estimate");
  const payout = element("output", "", "—");
  payout.setAttribute("aria-label", "예상 반환");
  estimate.append(element("span", "", "예상 반환"), payout);
  const feedback = element("p", "feedback");
  feedback.id = "prediction-feedback";
  feedback.setAttribute("aria-live", "polite");
  odds.setAttribute("aria-describedby", feedback.id);
  const submit = element("button", "button", "예측 제출");
  submit.type = "submit";
  form.append(odds, stakeBox, estimate, feedback, submit,
    element("p", "prediction-policy", "경기 시작 예정 시각 5분 전 마감 · 실제 시작이나 종결 확인 후 예측 공개"));

  function updateEstimate(chosen = shortcuts.querySelector('[aria-pressed="true"]'), required = false) {
    const side = form.querySelector('input[name="side"]:checked')?.value;
    const balance = state.wallet ? BigInt(state.wallet.balance) : null;
    const stake = normalizedStake(amount.value);
    balanceLabel.textContent = balance == null ? "잔액 확인 불가" : "보유 " + points(balance);
    for (const button of shortcuts.children) {
      const value = button.dataset.stake;
      button.disabled = value === "all" ? balance == null || balance === 0n : balance != null && BigInt(value) > balance;
      button.setAttribute("aria-pressed", String(button === chosen && !button.disabled));
    }
    let error = "";
    if (!stake && (required || amount.value.trim())) error = "1P 이상의 정수로 입력해 주세요.";
    else if (stake && balance != null && BigInt(stake) > balance) error = "사용 가능한 포인트를 초과했습니다.";
    stakeError.textContent = error;
    if (error) amount.setAttribute("aria-invalid", "true");
    else amount.removeAttribute("aria-invalid");
    payout.textContent = error ? "—" : projectedPoints(stake, detail.market.odds[side]);
    return error ? "" : stake;
  }

  odds.addEventListener("change", () => {
    if (feedback.dataset.choiceError) {
      feedback.textContent = "";
      delete feedback.dataset.choiceError;
    }
    updateEstimate();
  });
  amount.addEventListener("input", () => updateEstimate(null));
  updateEstimate();
  form.addEventListener("submit", async event => {
    event.preventDefault();
    if (submit.disabled || pendingPredictions.has(detail.fixtureId)) return;
    const selected = form.querySelector('input[name="side"]:checked')?.value;
    const stake = updateEstimate(undefined, true);
    if (!Object.hasOwn(sideLabels, selected)) {
      feedback.dataset.choiceError = "true";
      feedback.textContent = "예상 결과를 선택해 주세요.";
      odds.querySelector("input")?.focus();
      return;
    }
    if (!stake) {
      amount.focus();
      return;
    }
    const member = state.member;
    if (!member || !acceptingPredictions(detail)) {
      renderFixture(detail, isActive);
      fixturePanel.focus({ preventScroll: true });
      return;
    }
    submit.disabled = true;
    delete feedback.dataset.choiceError;
    feedback.textContent = "접수 중입니다.";
    // The API expects a JSON integer. Keep the exact decimal digits instead of rounding through Number.
    const body = '{"roundNo":' + detail.market.roundNo + ',"side":' + JSON.stringify(selected)
      + ',"stakePoints":' + stake + '}';
    try {
      await sendPrediction({ fixtureId: detail.fixtureId, member, body, sending: false, retryAt: 0 }, async error => {
        if (!isActive() || !form.isConnected) return false;
        if (error.code === "INSUFFICIENT_POINTS") {
          feedback.textContent = "잔액이 바뀌었습니다. 입력한 포인트를 확인해 주세요.";
          await refreshMemberData();
          if (isActive()) updateEstimate(undefined, true);
        } else if (error.status === 409 || error.code === "INVALID_SIDE") {
          feedback.textContent = "최신 경기 정보를 확인하고 있습니다.";
          await refreshMemberData();
          if (isActive()) {
            void openFixture(detail.fixtureId, fixtureTrigger, {
              notice: "접수 조건이 바뀌어 경기 정보를 갱신했습니다.", reveal: false
            });
          }
        } else {
          feedback.textContent = "접수할 수 없습니다. 로그인 상태와 입력한 내용을 확인해 주세요.";
        }
        return true;
      });
    } finally {
      submit.disabled = false;
    }
  });
  return form;
}

function renderFixture(detail, isActive, receipt) {
  clearTimeout(fixtureDeadline);
  mountedFixture = { detail, isActive };
  const own = receipt ?? receiptFor(detail.fixtureId, detail.market.roundNo);
  const command = pendingPredictions.get(detail.fixtureId);
  const accepting = acceptingPredictions(detail);
  fixtureContent.replaceChildren(fixtureHeading(detail, accepting));
  if (detail.market.basis === "INCLUDING_OVERTIME") {
    const policy = {
      basketball: "농구 · 연장 포함 최종 승자",
      american_football: "미식축구 · 연장 포함 최종 승자 · 최종 무승부 시 투입 포인트 전액 반환",
      hockey: "아이스하키 · 연장·승부치기 포함 최종 승자"
    }[detail.sportCode] ?? "연장 포함 최종 승자";
    fixtureContent.append(element("p", "prediction-policy", policy));
  }
  if (command) {
    fixtureContent.append(predictionRetry(command));
  } else if (own) {
    const summary = receiptSummary(own);
    if (receipt) summary.setAttribute("role", "status");
    fixtureContent.append(summary);
  } else if (accepting && state.member) {
    fixtureContent.append(predictionForm(detail, isActive));
  } else {
    if (Object.keys(detail.market.odds).length) fixtureContent.append(oddsFields(detail.market, false));
    if (accepting) fixtureContent.append(loginButton("button", "로그인하고 예측"));
  }
  const preview = fixturePreview(detail);
  if (preview) fixtureContent.append(preview);
  fixtureContent.append(fanPickSection(detail, isActive));
  if (accepting) {
    fixtureDeadline = setTimeout(() => {
      if (!isActive()) return;
      const restoreFocus = fixturePanel.contains(document.activeElement);
      renderFixture(detail, isActive, receipt);
      renderList();
      if (restoreFocus) fixturePanel.focus({ preventScroll: true });
    }, Date.parse(detail.market.closesAt) - Date.now() + 10);
  }
}

function placeFixturePanel() {
  const sidebar = byId("schedule-sidebar");
  if (!stackedBoard.matches && fixturePanel.parentElement === sidebar) return;
  const focused = document.activeElement;
  if (stackedBoard.matches) {
    const list = byId("fixture-list");
    const anchor = list.querySelector('.fixture-row[aria-expanded="true"]') ?? list;
    if (anchor === list) {
      if (list.previousElementSibling !== fixturePanel) list.before(fixturePanel);
    } else if (anchor.nextElementSibling !== fixturePanel) {
      anchor.after(fixturePanel);
    }
  } else {
    sidebar.append(fixturePanel);
  }
  if (fixturePanel.contains(focused) && document.activeElement !== focused) focused.focus({ preventScroll: true });
}

function revealFixture() {
  const panel = fixturePanel.getBoundingClientRect();
  const action = fixtureContent.querySelector("[data-open-login], .prediction-form .odds, #retry-prediction") ?? fixtureMeta;
  const sidebar = stackedBoard.matches ? null : byId("schedule-sidebar").getBoundingClientRect();
  const top = Math.max(0, sidebar?.top ?? 0);
  const bottom = Math.min(innerHeight, sidebar?.bottom ?? innerHeight);
  if (panel.top < top || action.getBoundingClientRect().bottom > bottom) {
    fixturePanel.scrollIntoView({ block: "start", behavior: "instant" });
  }
}

function markSelectedFixture() {
  for (const button of byId("fixture-list").querySelectorAll(".fixture-row")) {
    button.setAttribute("aria-expanded", String(button.dataset.fixtureId === state.selectedFixture));
  }
  byId("featured-open").setAttribute("aria-expanded", String(state.selectedFixture != null
    && state.featured?.fixtureId === state.selectedFixture));
}

function closeFixture({ restoreFocus = true } = {}) {
  const trigger = fixtureTrigger?.isConnected ? fixtureTrigger
    : byId("fixture-list").querySelector('.fixture-row[aria-expanded="true"]')
      ?? byId("fixture-filter").querySelector('[aria-pressed="true"]');
  ++fixtureRequest;
  clearTimeout(fixtureDeadline);
  mountedFixture = null;
  fixtureTrigger = null;
  state.selectedFixture = null;
  saveView();
  fixturePanel.hidden = true;
  fixtureContent.replaceChildren();
  markSelectedFixture();
  if (restoreFocus) trigger?.focus();
}

async function openFixture(id, trigger, { notice = "", reveal = true } = {}) {
  const revision = ++fixtureRequest;
  clearTimeout(fixtureDeadline);
  const isActive = () => revision === fixtureRequest;
  const rowClick = trigger?.classList.contains("fixture-row");
  const rowTop = stackedBoard.matches && rowClick ? trigger.getBoundingClientRect().top : null;
  state.selectedFixture = id;
  saveView();
  fixtureTrigger = trigger;
  markSelectedFixture();
  placeFixturePanel();
  fixturePanel.hidden = false;
  fixtureMeta.replaceChildren(element("span", "", "경기 상세"));
  fixtureContent.setAttribute("aria-busy", "true");
  const loading = element("p", "fixture-message", "경기 정보를 불러오는 중입니다.");
  loading.setAttribute("role", "status");
  fixtureContent.replaceChildren(loading);
  if (reveal || fixturePanel.contains(document.activeElement)) fixturePanel.focus({ preventScroll: true });
  if (rowTop != null) {
    const offset = trigger.getBoundingClientRect().top - rowTop;
    if (Math.abs(offset) > 1) window.scrollBy({ top: offset, behavior: "instant" });
  }
  if (reveal) revealFixture();
  try {
    const [detail] = await Promise.all([read("/api/v1/fixtures/" + encodeURIComponent(id)), memberReady]);
    if (!isActive()) return;
    renderFixture(detail, isActive);
    if (notice) {
      const message = element("p", "fixture-message", notice);
      message.setAttribute("role", "status");
      fixtureContent.prepend(message);
    }
    if (reveal && fixturePanel.contains(document.activeElement)) revealFixture();
  } catch (error) {
    if (!isActive()) return;
    if (error.status === 404) {
      state.selectedFixture = null;
      saveView();
      markSelectedFixture();
      fixtureContent.replaceChildren(element("p", "fixture-message", "선택한 경기 일정을 찾을 수 없습니다."));
    } else {
      const retry = retryButton(() => openFixture(id, trigger), error.retryAt ?? 0, "button");
      fixtureContent.replaceChildren(element("p", "fixture-message", "경기 정보를 불러올 수 없습니다."), retry);
    }
  } finally {
    if (isActive()) fixtureContent.setAttribute("aria-busy", "false");
  }
}

const dateNode = byId("schedule-date");
const periodOptions = byId("schedule-period");
const rangeForm = byId("custom-range-form");
const rangeToggle = byId("range-toggle");
const fromInput = byId("fixture-from");
const toInput = byId("fixture-to");
const rangeMessage = byId("range-error");

function activeRange() {
  return state.customRange ?? rangeForPeriod(state.period, date);
}

function markPeriod() {
  const { fromDate, toDate } = activeRange();
  fromInput.value = fromDate;
  toInput.value = toDate;
  setRangeError();
  rangeToggle.classList.toggle("selected", Boolean(state.customRange));
  for (const option of periodOptions.querySelectorAll("button")) {
    option.setAttribute("aria-pressed", String(!state.customRange && option.dataset.period === state.period));
  }
}

function setRangeError(message = "", invalid = null) {
  for (const input of [fromInput, toInput]) {
    input.removeAttribute("aria-invalid");
    input.removeAttribute("aria-describedby");
  }
  rangeMessage.textContent = message;
  if (invalid) {
    invalid.setAttribute("aria-invalid", "true");
    invalid.setAttribute("aria-describedby", rangeMessage.id);
    invalid.focus();
  }
}

function toggleRangeForm(open) {
  rangeForm.hidden = !open;
  rangeToggle.setAttribute("aria-expanded", String(open));
}

function syncCalendar(reload = false) {
  const now = new Date();
  const today = dateInKst(now);
  const dayChanged = today !== date;
  if (dayChanged) {
    date = today;
    dateNode.dateTime = today;
    dateNode.textContent = formatKstDate.format(now) + " · KST";
    todayRequest = null;
    state.todayFixtures = null;
    state.featuredUnavailable = false;
    state.featured = null;
    renderFeatured();
  }
  if (dayChanged || reload) {
    const range = activeRange();
    if (rangeForm.hidden) markPeriod();
    if (reload || range.fromDate !== state.range?.fromDate || range.toDate !== state.range?.toDate) {
      selectionToCheck = fixtureRequest;
      void loadSchedule(range);
    } else {
      renderList();
    }
    if (dayChanged && (range.fromDate !== today || range.toDate !== today)) void loadToday();
  }
  clearTimeout(calendarTimer);
  calendarTimer = setTimeout(syncCalendar, untilNextKstDay(today, now));
}

function selectPeriod(period, customRange = null) {
  state.period = period;
  state.customRange = customRange;
  state.shownMatches = shownInitially;
  toggleRangeForm(false);
  saveView();
  syncCalendar(true);
}

function openWeeklySchedule() {
  selectPeriod("week");
  periodOptions.querySelector('[data-period="week"]').focus();
}

function markFilter() {
  for (const option of byId("sport-filter").querySelectorAll("button")) {
    option.setAttribute("aria-pressed", String(option.dataset.sport === state.sport));
  }
  for (const option of byId("league-filter").querySelectorAll("button")) {
    option.setAttribute("aria-pressed", String(option.dataset.league === state.league));
  }
  for (const option of byId("fixture-filter").querySelectorAll("button")) {
    option.setAttribute("aria-pressed", String(option.dataset.filter === state.filter));
  }
}

function applyFilters() {
  state.shownMatches = shownInitially;
  selectionToCheck = fixtureRequest;
  markFilter();
  saveView();
  renderList();
}

periodOptions.addEventListener("click", event => {
  const button = event.target.closest("button[data-period]");
  if (button) selectPeriod(button.dataset.period);
});
rangeToggle.addEventListener("click", () => {
  syncCalendar();
  const opening = rangeForm.hidden;
  if (opening) markPeriod();
  toggleRangeForm(opening);
});
rangeForm.addEventListener("submit", event => {
  event.preventDefault();
  const fromDate = fromInput.value;
  const toDate = toInput.value;
  const error = rangeError(fromDate, toDate);
  if (error) {
    setRangeError(error, validDay(fromDate) ? toInput : fromInput);
    return;
  }
  selectPeriod("today", { fromDate, toDate });
  rangeToggle.focus({ preventScroll: true });
});
rangeForm.addEventListener("input", () => setRangeError());
byId("fixture-filter").addEventListener("click", event => {
  const button = event.target.closest("button[data-filter]");
  if (!button) return;
  state.filter = button.dataset.filter;
  applyFilters();
});
byId("sport-filter").addEventListener("click", event => {
  const button = event.target.closest("button[data-sport]");
  if (!button || button.dataset.sport === state.sport) return;
  state.sport = button.dataset.sport;
  state.league = "";
  renderLeagueOptions();
  applyFilters();
});
byId("league-filter").addEventListener("click", event => {
  const button = event.target.closest("button[data-league]");
  if (!button || button.dataset.league === state.league) return;
  state.league = button.dataset.league;
  applyFilters();
});
byId("expand-schedule").addEventListener("click", showMoreMatches);
byId("featured-schedule").addEventListener("click", openWeeklySchedule);
stackedBoard.addEventListener("change", placeFixturePanel);
byId("close-fixture").addEventListener("click", () => closeFixture());
fixturePanel.addEventListener("keydown", event => {
  if (event.key === "Escape") closeFixture();
});
byId("featured-open").addEventListener("click", event => {
  if (state.featured) void openFixture(state.featured.fixtureId, event.currentTarget);
});
byId("retry-leagues").addEventListener("click", loadLeagues);
byId("sign-out").addEventListener("click", signOut);
document.addEventListener("click", event => {
  if (event.target.closest("[data-open-login]")) showLogin();
});
byId("edit-nickname").addEventListener("click", openNickname);
byId("open-ledger").addEventListener("click", openLedger);
dialog.addEventListener("close", () => {
  if (dialog.open) return;
  ++dialogRequest;
  byId("dialog-back").onclick = null;
});
markFilter();
void loadLeagues();
const memberReady = loadMember();
syncCalendar(true);
window.addEventListener("pageshow", event => {
  if (event.persisted) {
    byId("operator-link").hidden = true;
    void loadMember();
  }
});
window.addEventListener("focus", () => syncCalendar());
document.addEventListener("visibilitychange", () => {
  if (!document.hidden) syncCalendar();
});
if (validId(savedView.fixture)) void openFixture(savedView.fixture, null);
restoreLoginOutcome();
