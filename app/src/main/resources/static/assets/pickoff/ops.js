import { read } from "./api.js";
import { element, matchupTitle, time } from "./fixture-view.js";
import { dateInKst, getSchedule, validDay } from "./schedule.js";

const el = id => document.getElementById(id);
const work = el("work");
const reservationFields = el("reserve").elements;
const sections = ["fixtures", "register", "big-match", "reviews"];
const names = {
  fixtureId: "경기 ID", matchup: "대진", leagueId: "대회 ID", homeTeamId: "홈 팀 ID", awayTeamId: "원정 팀 ID",
  roundNo: "회차", revision: "수정 버전", phase: "경기 상태", startsAt: "시작 시각", closesAt: "접수 마감",
  endsAt: "종료 시각", reviewId: "검토 ID", evidenceVersion: "근거 버전", reviewKind: "검토 종류",
  state: "처리 상태", reason: "사유", step: "확인 단계", nextCheckAt: "다음 확인", refundEligibleAt: "환불 가능 시각",
  commandId: "명령 번호", action: "처리 작업", recordedAt: "접수 시각", decidedAt: "판정 시각", scheduledAt: "예약 시각",
  decision: "판정", splitFixtureId: "분리된 경기 ID"
};
const labels = {
  REGISTER: "경기 등록", PUBLISH_ODDS: "배당 게시", CHANGE_SCHEDULE: "일정 변경", HOLD_RESULT: "결과 보류",
  CONFIRM_RESULT: "점수 확정", IDENTITY: "경기 식별", RESULT: "경기 결과", SCHEDULED: "예정", LIVE: "진행 중",
  POSTPONED: "연기", FINISHED: "종료", CANCELLED: "취소", OPEN: "진행 중", RESOLVED: "처리 완료",
  KEEP_ORIGINAL: "원래 대진 유지", SPLIT: "별도 경기로 분리", REPLACED: "대체 경기로 판정",
  RECHECK: "재조회 예약", REFUND: "환불", REVIEW: "운영자 검토", MISSING_SCORE: "점수 미확인"
};
const messages = {
  MANUAL_ENTITY_CONFLICT: "같은 이름의 대회 또는 팀이 있습니다. 기존 ID를 확인해 주세요.",
  MANUAL_FIXTURE_CHANGED: "경기가 변경되었습니다. 같은 경기 ID로 다시 조회해 주세요.",
  REVIEW_CHANGED: "검토 근거가 변경되었습니다. 최신 내용을 다시 조회해 주세요.",
  REVIEW_DECIDED: "이미 처리된 검토입니다. 최신 결과를 조회해 주세요.",
  REFUND_NOT_DUE: "아직 환불 조건을 충족하지 않았습니다. 검토 상세에서 가능 시각을 확인해 주세요.",
  BIG_MATCH_SCHEDULER_UNAVAILABLE: "이 사이트에서는 빅매치 예약을 사용할 수 없습니다.",
  BIG_MATCH_PUBLICATION_PENDING: "예약은 저장됐습니다. 같은 요청을 다시 보내 반영 여부를 확인하세요.",
  BIG_MATCH_WINDOW_STARTED: "이미 시작된 예약 구간입니다. 시각을 확인해 주세요.",
  INVALID_BIG_MATCH_WINDOW: "예약은 5분 이상이어야 합니다. 시작·종료 시각을 확인해 주세요."
};
const minimumReservationMs = 5 * 60_000;
const reservationLeadMs = 2 * 60 * 60_000;
const clock = new Intl.DateTimeFormat("ko-KR", {timeZone: "Asia/Seoul", dateStyle: "short", timeStyle: "medium"});
const formClock = new Intl.DateTimeFormat("en-GB", {
  timeZone: "Asia/Seoul", hour: "2-digit", minute: "2-digit", second: "2-digit", hourCycle: "h23"
});
const reservationTime = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul", year: "numeric", month: "short", day: "numeric",
  hour: "2-digit", minute: "2-digit", second: "2-digit", hourCycle: "h23"
});
let reservationRequest = 0, reservationCursor = null, endedReservations = false;
let reservationScheduleRequest = 0, reservationFixtureRequest = 0;
let reservationFixtures = new Map(), reservationFixture = null;
let selectedReservationId = "";
const automaticReservationTimes = new Map();
let account, fixture, review, cursor, pending, task, activeSection, generation = 0;

function message(text, error = false) {
  el("feedback").textContent = text;
  el("feedback").dataset.error = String(error);
}

function facts(target, data) {
  target.replaceChildren();
  for (const [key, value] of Object.entries(data)) {
    if (!names[key] || value == null || typeof value === "object") continue;
    const title = document.createElement("dt");
    const result = document.createElement("dd");
    title.textContent = names[key];
    result.textContent = key.endsWith("At") ? clock.format(new Date(value)) : (labels[value] ?? String(value));
    target.append(title, result);
  }
}

function clearPending() {
  pending = null;
  el("recovery").hidden = true;
}

function closeAccess(text) {
  generation++;
  reservationRequest++;
  reservationCursor = null;
  endedReservations = false;
  el("reservation-status").textContent = "";
  el("reservations").removeAttribute("aria-busy");
  reservationScheduleRequest++;
  clearReservationFixture();
  setReservationOptions([]);
  el("retry-reserve-schedule").hidden = true;
  account = fixture = review = cursor = task = activeSection = null;
  clearPending();
  if (el("confirm").open) el("confirm").close("cancel");
  el("confirm-message").textContent = "";
  work.hidden = true;
  for (const form of work.querySelectorAll("form")) form.reset();
  for (const id of ["reservations", "holds", "review-state", "fixture-state", "receipt-fields", "evidence"]) el(id).replaceChildren();
  for (const id of ["receipt", "review-tools", "fixture-tools", "next-holds", "more-reservations"]) el(id).hidden = true;
  work.removeAttribute("aria-busy");
  el("access").textContent = text;
  el("check-access").hidden = false;
  message("");
}

async function checkAccess() {
  closeAccess("운영 권한을 확인하는 중입니다.");
  const check = generation;
  el("check-access").hidden = true;
  try {
    const profile = await read("/api/v1/me", {cache: "no-store"});
    if (check !== generation) return;
    if (!profile.isOperator) return closeAccess("운영 권한이 필요합니다. 홈에서 로그인한 계정을 확인해 주세요.");
    account = profile;
    el("access").textContent = profile.nickname + " · 운영자";
    work.hidden = false;
    syncForms();
    activate();
  } catch (error) {
    if (check === generation) closeAccess(error.status === 401 ? "로그인이 필요합니다. 홈에서 로그인해 주세요." : "회원 정보를 확인할 수 없습니다. 잠시 후 다시 확인해 주세요.");
  }
}

async function request(path, options) {
  const owner = account;
  const value = await read("/api/v1/ops" + path, {cache: "no-store", ...options});
  if (!owner || owner !== account) throw new Error("account changed");
  return value;
}

async function run(action) {
  if (!account || task) return;
  const active = task = Symbol();
  work.setAttribute("aria-busy", "true");
  const buttons = [...work.querySelectorAll("button:enabled")];
  buttons.forEach(button => { button.disabled = true; });
  try {
    await action();
  } catch (error) {
    if (task !== active) return;
    if (error.status === 401 || error.code === "CSRF_INVALID") {
      closeAccess("로그인 상태가 변경되었습니다. 홈에서 계정을 확인해 주세요.");
    } else if (error.code === "OPERATOR_REQUIRED") {
      closeAccess("운영 권한이 회수되었습니다. 홈에서 계정을 확인해 주세요.");
    } else {
      if (error.code === "MANUAL_FIXTURE_CHANGED") setFixture(null);
      if (["REVIEW_CHANGED", "REVIEW_DECIDED"].includes(error.code)) setReview(null);
      const fallback = error.status === 404 ? "입력한 ID를 찾을 수 없습니다." :
        error.status === 409 ? "현재 상태와 충돌합니다. 최신 내용을 다시 조회해 주세요." :
        [400, 422].includes(error.status) ? "입력한 값과 처리 조건을 확인해 주세요." :
        "응답을 확인하지 못했습니다. 잠시 후 다시 시도해 주세요.";
      message(messages[error.code] ?? fallback, true);
    }
  } finally {
    buttons.forEach(button => { button.disabled = false; });
    if (task === active) { task = null; work.removeAttribute("aria-busy"); }
  }
}

function confirmChange(text) {
  const dialog = el("confirm");
  el("confirm-message").textContent = text;
  dialog.returnValue = "cancel";
  dialog.showModal();
  return new Promise(resolve => dialog.addEventListener("close", () => resolve(dialog.returnValue === "accept"), {once: true}));
}

async function sendCommand(command) {
  if (!account) return;
  if (command.retryAt > Date.now()) { message("잠시 뒤 같은 요청을 다시 확인해 주세요."); return; }
  const owner = account;
  let response;
  try {
    response = await request(command.path, { method: command.method,
      headers: {"Content-Type": "application/json", "X-CSRF-Token": owner.csrfToken}, body: command.body });
  } catch (error) {
    if (owner !== account) throw error;
    if (error.code === "BIG_MATCH_PUBLICATION_PENDING") void loadReservations();
    if ((!error.status || error.status >= 500) && error.code !== "BIG_MATCH_SCHEDULER_UNAVAILABLE") {
      pending = command;
      pending.retryAt = error.retryAt ?? 0;
      el("recovery").hidden = false;
    } else clearPending();
    throw error;
  }
  clearPending();
  const changes = typeof response.state === "object" ? response.state : {};
  facts(el("receipt-fields"), {...response, ...changes});
  el("receipt").hidden = false;
  message(command.success);
  if (command.done) await command.done(response);
}

async function command(path, body, success, {method = "PUT", confirm, done} = {}) {
  if (pending) { message("결과를 확인하지 못한 작업이 있습니다. 같은 요청으로 재시도해 주세요.", true); return; }
  if (confirm && !await confirmChange(confirm)) return;
  await sendCommand({path, body: JSON.stringify(body), method, success, done});
}

function setFixture(data) {
  if (fixture?.fixtureId !== data?.fixtureId) {
    for (const id of ["odds", "schedule-command", "result-command"]) el(id).reset();
    syncForms();
  }
  fixture = data;
  el("fixture-tools").hidden = !data;
  facts(el("fixture-state"), data ?? {});
  if (data) el("lookup-fixture").elements.fixtureId.value = data.fixtureId;
}

function setReview(data) {
  if (review?.reviewId !== data?.reviewId) el("review-command").reset();
  review = data;
  el("review-tools").hidden = !data;
  facts(el("review-state"), data ? {
    reviewId: data.reviewId,
    matchup: matchupTitle(data.homeTeamName, data.awayTeamName),
    ...data,
    fixtureId: null
  } : {});
  el("evidence").textContent = "";
  if (!data) return;
  el("lookup-review").elements.reviewId.value = data.reviewId;
  const options = data.reviewKind === "IDENTITY" ? ["KEEP_ORIGINAL", "SPLIT", "REPLACED"] : ["RECHECK", "REFUND"];
  el("review-command").elements.action.replaceChildren(...options.map(key => new Option(labels[key], key)));
  el("review-command").hidden = data.state !== "OPEN";
  el("evidence").textContent = JSON.stringify(data.proof, null, 2);
}

async function loadReview(id) {
  setReview(null);
  const detail = await request("/holds/" + id);
  const proof = {근거: detail.evidence, 처리결과: detail.resolution};
  if (detail.reviewKind === "IDENTITY") {
    const identity = await request("/identity-reviews/" + id);
    proof.원래대진 = identity.original;
    proof.후보대진 = identity.candidate;
    if (identity.evidenceVersion !== detail.evidenceVersion || identity.state !== detail.state) {
      throw Object.assign(new Error("review changed"), {code: "REVIEW_CHANGED"});
    }
  }
  setReview({...detail, proof});
}

const windowLabels = { UPCOMING: "예정", ACTIVE: "진행 중", ENDED: "종료" };
function reservationRow(item) {
  const row = element("li");
  const header = element("header");
  header.append(element("strong", "", (item.homeName ?? "홈 팀 미정") + " vs " + (item.awayName ?? "원정 팀 미정")),
    element("span", "reservation-window", windowLabels[item.window]));
  const interval = element("p", "", reservationTime.formatRange(new Date(item.startsAt), new Date(item.endsAt)) + " KST");
  const publication = item.publishedAt ? "라우팅 반영 완료" : "라우팅 반영 대기";
  row.append(header, interval, element("small", "", item.leagueName + " · 경기 " + item.fixtureId + " · " + publication));
  return row;
}

async function loadReservations(more = false) {
  if (!account || activeSection !== "big-match") return;
  const revision = ++reservationRequest;
  const list = el("reservations"), status = el("reservation-status"), next = el("more-reservations");
  const params = new URLSearchParams({ended: String(endedReservations), limit: "20"});
  if (more && reservationCursor) params.set("cursor", reservationCursor);
  else {
    reservationCursor = null;
    list.replaceChildren();
  }
  for (const button of el("big-match").querySelectorAll("[data-ended]")) {
    button.setAttribute("aria-pressed", String(button.dataset.ended === String(endedReservations)));
  }
  list.setAttribute("aria-busy", "true");
  next.hidden = true;
  status.textContent = "예약을 불러오는 중…";
  try {
    const page = await request("/big-matches?" + params);
    if (revision !== reservationRequest) return;
    list.append(...page.items.map(reservationRow));
    reservationCursor = page.nextCursor;
    status.textContent = list.children.length ? "" : endedReservations ? "종료된 예약이 없습니다." : "예정되거나 진행 중인 빅매치 예약이 없습니다.";
  } catch (error) {
    if (revision !== reservationRequest) return;
    if (error.status === 401 || error.status === 403) {
      closeAccess("운영 권한을 확인할 수 없습니다. 홈에서 로그인한 계정을 확인해 주세요.");
    } else status.textContent = "예약 목록을 불러오지 못했습니다. 다시 시도해 주세요.";
  } finally {
    if (revision === reservationRequest) {
      list.removeAttribute("aria-busy");
      next.hidden = !reservationCursor;
    }
  }
}

function reservationStatus(id, text) {
  const status = el(id);
  if (status.textContent !== text) status.textContent = text;
  status.hidden = !text;
}

function setReservationOptions(fixtures, status = "") {
  const choice = reservationFields.fixtureChoice;
  reservationFixtures = new Map(fixtures.map(item => [item.fixtureId, item]));
  choice.replaceChildren(new Option("목록에서 선택", ""), ...fixtures.map(item => new Option(
    time(item.startsAt) + " · " + matchupTitle(item.home?.name, item.away?.name), item.fixtureId)));
  choice.disabled = !fixtures.length;
  reservationStatus("reserve-schedule-status", status);
}

async function loadReservationOptions() {
  if (!account) return;
  const revision = ++reservationScheduleRequest;
  const isCurrent = () => revision === reservationScheduleRequest;
  const day = reservationFields.fixtureDate.value;
  if (reservationFields.fixtureChoice.value) clearReservationFixture();
  const retry = el("retry-reserve-schedule");
  retry.hidden = true;
  if (!validDay(day)) {
    setReservationOptions([], "경기 날짜를 선택해 주세요.");
    return;
  }
  setReservationOptions([], "경기 목록을 불러오는 중…");
  try {
    const games = await getSchedule({fromDate: day, toDate: day}, isCurrent);
    if (isCurrent()) setReservationOptions(games, games.length ? "" : "이 날짜에 등록된 경기가 없습니다.");
  } catch {
    if (!isCurrent()) return;
    setReservationOptions([], "경기 목록을 불러오지 못했습니다.");
    retry.hidden = false;
  }
}

function clearReservationFixture() {
  reservationFixtureRequest++;
  if (reservationFields.fixtureId.value === selectedReservationId) reservationFields.fixtureId.value = "";
  selectedReservationId = "";
  for (const [input, value] of automaticReservationTimes) {
    if (input.value === value) input.value = "";
  }
  automaticReservationTimes.clear();
  reservationFixture = null;
  reservationStatus("reserve-fixture-status", "");
}

function showReservationFixture() {
  if (!reservationFixture) return;
  const {home, away, startsAt} = reservationFixture;
  const matchup = matchupTitle(home?.name, away?.name);
  const timing = startsAt ? " · 킥오프 " + reservationTime.format(new Date(startsAt)) + " (한국 시간)" :
    " · 킥오프 미정. 예약 시각을 직접 입력해 주세요.";
  const start = Date.parse(kst(reservationFields.startsAt.value));
  const hint = start <= Date.now() ? " 예약 시작 시각을 미래로 조정해 주세요." : "";
  reservationStatus("reserve-fixture-status", matchup + timing + hint);
}

function setReservationFixture(item) {
  reservationFixture = item;
  if (item.startsAt) {
    const end = new Date(item.startsAt);
    const start = new Date(end.getTime() - reservationLeadMs);
    for (const [input, time] of [[reservationFields.startsAt, start], [reservationFields.endsAt, end]]) {
      if (input.value && input.value !== automaticReservationTimes.get(input)) continue;
      input.value = dateInKst(time) + "T" + formClock.format(time);
      automaticReservationTimes.set(input, input.value);
    }
  }
  showReservationFixture();
}

async function findReservationFixture() {
  const input = reservationFields.fixtureId;
  const id = input.value;
  if (!id) {
    reservationStatus("reserve-fixture-status", "직접 찾을 경기 ID를 입력해 주세요.");
    input.focus();
    return;
  }
  if (!input.reportValidity()) return;
  const revision = ++reservationFixtureRequest;
  reservationStatus("reserve-fixture-status", "경기를 찾는 중…");
  try {
    const item = await read("/api/v1/fixtures/" + encodeURIComponent(id), {cache: "no-store"});
    if (revision !== reservationFixtureRequest || input.value !== id) return;
    setReservationFixture(item);
  } catch (error) {
    if (revision !== reservationFixtureRequest) return;
    reservationStatus("reserve-fixture-status", error.status === 404 ? "입력한 경기 ID를 찾을 수 없습니다." : "경기 정보를 불러오지 못했습니다. 다시 시도해 주세요.");
  }
}

async function loadHolds(more = false) {
  const list = el("holds");
  const page = await request("/holds?limit=20" + (more && cursor ? "&cursor=" + encodeURIComponent(cursor) : ""));
  if (!more) list.replaceChildren();
  for (const item of page.items) {
    const row = element("li");
    const summary = element("span", "hold-summary");
    summary.append(element("strong", "", matchupTitle(item.homeTeamName, item.awayTeamName)),
      element("small", "", item.roundNo + "회차 · " + (labels[item.reason] ?? item.reason)));
    row.append(summary);
    if (item.reviewId) {
      const open = document.createElement("button");
      open.type = "button"; open.className = "text-button"; open.textContent = "검토 " + item.reviewId + " 열기";
      open.addEventListener("click", () => run(() => loadReview(item.reviewId)));
      row.append(open);
    }
    list.append(row);
  }
  if (!list.children.length) {
    const row = document.createElement("li"); row.textContent = "현재 보류 중인 회차가 없습니다."; list.append(row);
  }
  cursor = page.nextCursor;
  el("next-holds").hidden = !cursor;
}

function syncForms() {
  const reg = el("register-form").elements;
  for (const [key, label] of [["league", "대회"], ["home", "홈 팀"], ["away", "원정 팀"]]) {
    const existing = reg[key + "Mode"].value === "existingId";
    const input = reg[key];
    input.parentElement.firstChild.textContent = label + (existing ? " ID" : " 이름");
    input.inputMode = existing ? "numeric" : "text";
    input.maxLength = existing ? 20 : 320;
    if (existing) delete input.dataset.maxChars; else input.dataset.maxChars = "160";
    input.setCustomValidity("");
    if (existing) input.pattern = "[1-9][0-9]{0,19}"; else input.removeAttribute("pattern");
    if (key === "league" && existing) input.setAttribute("list", "league-ids"); else input.removeAttribute("list");
  }
  const schedule = el("schedule-command").elements;
  schedule.startsAt.disabled = schedule.startsAt.parentElement.hidden = schedule.action.value !== "RESCHEDULE";
  const result = el("result-command").elements;
  for (const input of [result.homeGoals, result.awayGoals]) input.disabled = input.parentElement.hidden = result.action.value !== "CONFIRM";
}

function validateText(input) {
  const value = input.value.trim();
  const limit = Number(input.dataset.maxChars);
  const error = input.value && !value ? "공백 이외의 내용을 입력해 주세요." :
    Array.from(value).length > limit ? limit + "자 이하로 입력해 주세요." : "";
  input.setCustomValidity(error);
}

const kst = value => (value.length === 16 ? value + ":00" : value) + "+09:00";
function submit(id, action) {
  el(id).addEventListener("submit", event => {
    event.preventDefault();
    event.target.querySelectorAll("[data-max-chars]").forEach(validateText);
    if (!event.target.reportValidity()) return;
    const fields = Object.fromEntries(new FormData(event.target));
    void run(() => action(fields));
  });
}

submit("lookup-fixture", async fields => {
  setFixture(null);
  setFixture(await request("/fixtures/" + fields.fixtureId));
  message("최신 경기 정보를 불러왔습니다.");
});
submit("register-form", async fields => {
  const entity = key => ({[fields[key + "Mode"]]: fields[key].trim()});
  await command("/fixtures", {commandId: crypto.randomUUID(), league: entity("league"), home: entity("home"), away: entity("away"),
    seasonKey: fields.seasonKey.trim(), startsAt: kst(fields.startsAt), evidence: fields.evidence.trim()}, "수동 경기를 등록했습니다.", {
    method: "POST", done: receipt => {
      el("register-form").reset();
      syncForms();
      setFixture(receipt.state);
      activeSection = "fixtures";
      location.hash = "fixtures";
    }
  });
});

async function editFixture(action, fields, extra, success, confirm) {
  if (!fixture) return;
  const body = {commandId: crypto.randomUUID(), expectedRevision: fixture.revision, ...extra, evidence: fields.evidence.trim()};
  await command("/fixtures/" + fixture.fixtureId + "/" + action, body, success, {confirm, done: receipt => setFixture(receipt.state)});
}
submit("odds", f => editFixture("odds", f, {home: f.home, draw: f.draw, away: f.away}, "배당을 게시했습니다."));
submit("schedule-command", f => editFixture("schedule", f, {action: f.action, ...(f.startsAt && {startsAt: kst(f.startsAt)})},
  "경기 일정을 반영했습니다.", f.action === "CANCEL" ? "선택한 경기를 취소할까요?" : null));
submit("result-command", f => editFixture("result", f, {action: f.action, ...(f.action === "CONFIRM" && {homeGoals: Number(f.homeGoals), awayGoals: Number(f.awayGoals)})},
  "경기 결과를 반영했습니다.", f.action === "CONFIRM" ? "정규시간 " + f.homeGoals + " 대 " + f.awayGoals + "로 확정할까요?" : null));
submit("reserve", async f => {
  const fixtureId = f.fixtureId;
  if (!fixtureId) {
    message("경기를 선택하거나 경기 ID를 입력해 주세요.", true);
    (reservationFields.fixtureChoice.disabled ? reservationFields.fixtureId : reservationFields.fixtureChoice).focus();
    return;
  }
  const startsAt = kst(f.startsAt), endsAt = kst(f.endsAt);
  if (Date.parse(endsAt) - Date.parse(startsAt) < minimumReservationMs) {
    message("예약 구간은 5분 이상이어야 합니다.", true);
    return;
  }
  await command("/fixtures/" + encodeURIComponent(fixtureId) + "/big-match", {startsAt, endsAt},
    "빅매치 예약 반영을 확인했습니다.", {done: () => loadReservations()});
});
submit("lookup-review", f => loadReview(f.reviewId));
submit("review-command", async f => {
  if (!review) return;
  const id = review.reviewId;
  const body = {expectedVersion: review.evidenceVersion, reason: f.reason.trim()};
  let path;
  if (review.reviewKind === "IDENTITY") {
    body.action = f.action;
    path = "/identity-reviews/" + id + "/decision";
  } else path = "/holds/" + id + (f.action === "REFUND" ? "/refund" : "/recheck");
  await command(path, body, labels[f.action] + " 처리를 확인했습니다.", {
    confirm: "검토 " + id + "에 ‘" + labels[f.action] + "’ 처리를 반영할까요?",
    done: async () => { setReview(null); await loadHolds(); await loadReview(id); }
  });
});

function activate() {
  const key = location.hash.slice(1);
  const section = sections.includes(key) ? key : "big-match";
  if (activeSection && activeSection !== section) {
    if (!pending) message("");
    el("receipt").hidden = true;
    el("receipt-fields").replaceChildren();
  }
  activeSection = section;
  for (const id of sections) el(id).hidden = id !== section;
  for (const a of work.querySelectorAll("nav a")) {
    if (a.hash === "#" + section) a.setAttribute("aria-current", "page"); else a.removeAttribute("aria-current");
  }
  if (section === "big-match") {
    void loadReservations();
    if (!reservationFields.fixtureDate.value) {
      reservationFields.fixtureDate.value = dateInKst(new Date());
      void loadReservationOptions();
    }
  }
  if (account && section === "reviews") void run(loadHolds);
  if (account && section === "register" && !el("league-ids").children.length) {
    const owner = account;
    read("/api/v1/leagues").then(result => {
      if (owner === account) el("league-ids").replaceChildren(...result.items.filter(league => !league.sportCode || league.sportCode === "soccer")
        .map(league => new Option(league.name, league.leagueId)));
    }).catch(() => {});
  }
}

work.addEventListener("input", event => {
  if (event.target.hasAttribute("data-max-chars")) validateText(event.target);
});
work.addEventListener("reset", event => {
  event.target.querySelectorAll("[data-max-chars]").forEach(input => input.setCustomValidity(""));
});
work.addEventListener("change", event => {
  if (event.target.name?.endsWith("Mode")) event.target.form.elements[event.target.name.slice(0, -4)].value = "";
  syncForms();
});
el("refresh-reservations").addEventListener("click", () => loadReservations());
el("more-reservations").addEventListener("click", () => loadReservations(true));
reservationFields.fixtureDate.addEventListener("change", loadReservationOptions);
el("retry-reserve-schedule").addEventListener("click", loadReservationOptions);
reservationFields.fixtureChoice.addEventListener("change", () => {
  clearReservationFixture();
  const item = reservationFixtures.get(reservationFields.fixtureChoice.value);
  if (!item) return;
  selectedReservationId = item.fixtureId;
  reservationFields.fixtureId.value = selectedReservationId;
  setReservationFixture(item);
});
reservationFields.fixtureId.addEventListener("input", () => {
  reservationFields.fixtureChoice.value = "";
  selectedReservationId = "";
  clearReservationFixture();
});
el("find-reserve-fixture").addEventListener("click", findReservationFixture);
for (const input of [reservationFields.startsAt, reservationFields.endsAt]) {
  input.addEventListener("input", () => {
    automaticReservationTimes.delete(input);
    showReservationFixture();
  });
}
el("big-match").addEventListener("click", event => {
  const button = event.target.closest("[data-ended]");
  if (!button || endedReservations === (button.dataset.ended === "true")) return;
  endedReservations = button.dataset.ended === "true";
  void loadReservations();
});
el("check-access").addEventListener("click", checkAccess);
el("load-holds").addEventListener("click", () => run(loadHolds));
el("next-holds").addEventListener("click", () => run(() => loadHolds(true)));
el("retry-command").addEventListener("click", () => { if (pending) void run(() => sendCommand(pending)); });
window.addEventListener("hashchange", activate);
window.addEventListener("pagehide", () => closeAccess(""));
window.addEventListener("pageshow", event => { if (event.persisted) void checkAccess(); });
void checkAccess();
