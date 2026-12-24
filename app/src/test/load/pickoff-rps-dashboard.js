const apis = {
  fixtures: { label: "경기 목록", path: "/api/v1/fixtures" },
  fixtureDetail: { label: "경기 상세", path: "/api/v1/fixtures/{fixtureId}" },
  leagues: { label: "리그 목록", path: "/api/v1/leagues" },
  leaderboard: { label: "순위", path: "/api/v1/leaderboard" }
};
const byId = id => document.getElementById(id);
const numberFormat = new Intl.NumberFormat("ko-KR", { maximumFractionDigits: 1 });
const formatRate = value => value === null ? "—" : `${numberFormat.format(value)} RPS`;
const formatPercent = (value, total) => value === null || total <= 0
  ? "—"
  : `${numberFormat.format(100 * value / total)}%`;
const rateForm = byId("rate-form");
const weightsForm = byId("weights-form");
const rateInput = byId("target-rps");
const connection = byId("connection");
const formsBeingEdited = new Set();
const samples = [];
let refreshSequence = 0;

const rows = Object.fromEntries(Object.entries(apis).map(([key, api]) => {
  const row = byId("api-rows").insertRow();
  const name = document.createElement("th");
  name.scope = "row";
  name.textContent = api.label;
  const path = document.createElement("small");
  const route = document.createElement("code");
  route.textContent = api.path;
  path.append(route);
  name.append(path);
  row.append(name);

  const input = document.createElement("input");
  input.type = "number";
  input.min = "0";
  input.step = "any";
  input.required = true;
  input.setAttribute("aria-label", `${api.label} 가중치`);
  row.insertCell().append(input);
  return [key, { input, applied: row.insertCell(), observed: row.insertCell() }];
}));

function recentAttempts(observed) {
  if (!observed) {
    samples.length = 0;
    return null;
  }
  const previous = samples.at(-1);
  if (previous && (observed.attempts < previous.attempts
      || observed.sampledAt <= previous.sampledAt)) samples.length = 0;
  samples.push(observed);
  while (samples.length > 2 && observed.sampledAt - samples[0].sampledAt > 5000) samples.shift();
  if (samples.length < 2) return null;

  const first = samples[0];
  const counts = Object.fromEntries(Object.keys(apis).map(key => [
    key, Math.max(0, observed.attemptsByApi[key] - first.attemptsByApi[key])
  ]));
  const seconds = (observed.sampledAt - first.sampledAt) / 1000;
  return {
    rps: (observed.attempts - first.attempts) / seconds,
    counts,
    total: Object.values(counts).reduce((sum, value) => sum + value, 0)
  };
}

function render(state) {
  const applied = state.observed?.applied;
  const recent = recentAttempts(state.observed);
  const appliedTotal = applied ? Object.values(applied.weights).reduce((sum, weight) => sum + weight, 0) : 0;
  const status = applied
    ? (applied.revision === state.revision ? "k6 설정 반영됨" : "k6 설정 반영 대기")
    : (state.observed ? "k6 실행 지표 대기" : "k6 연결 대기");
  if (connection.textContent !== status) connection.textContent = status;
  connection.dataset.ready = String(Boolean(applied) && applied.revision === state.revision);
  byId("desired-rate").textContent = formatRate(state.targetRps);
  byId("applied-rate").textContent = formatRate(applied?.targetRps ?? null);
  byId("observed-rate").textContent = formatRate(recent?.rps ?? null);
  byId("rate-range").textContent = `0~${numberFormat.format(state.maxRps)} RPS`;
  byId("weights-source").textContent = state.hasOverride ? "제어기에 적용한 설정" : "k6 실행 JSON 설정";
  byId("fixture-status").textContent = applied?.fixtureDetailReady === false
    ? "현재 실행에는 상세 조회용 경기 ID가 없습니다."
    : "";
  byId("run-options").textContent = `--address=${state.k6Address} -e CONTROL_URL=${window.location.origin}`;

  rateInput.max = state.maxRps;
  if (!formsBeingEdited.has(rateForm)) rateInput.value = state.targetRps;
  for (const [key, row] of Object.entries(rows)) {
    if (!formsBeingEdited.has(weightsForm)) row.input.value = state.apiWeights[key];
    row.applied.textContent = formatPercent(applied?.weights[key] ?? null, appliedTotal);
    row.observed.textContent = formatPercent(recent?.counts[key] ?? null, recent?.total ?? 0);
  }
}

async function refresh() {
  const sequence = ++refreshSequence;
  try {
    const response = await fetch("/api/state", { cache: "no-store" });
    if (!response.ok) throw new Error("제어기 상태를 읽을 수 없습니다.");
    const state = await response.json();
    if (sequence === refreshSequence) render(state);
  } catch {
    if (sequence !== refreshSequence) return;
    samples.length = 0;
    connection.dataset.ready = "false";
    connection.textContent = "제어기 연결 끊김";
    byId("applied-rate").textContent = "—";
    byId("observed-rate").textContent = "—";
    for (const row of Object.values(rows)) {
      row.applied.textContent = "—";
      row.observed.textContent = "—";
    }
  }
}

async function apply(patch, form, success) {
  const buttons = form.querySelectorAll("button");
  const feedback = form.querySelector(".feedback");
  buttons.forEach(button => { button.disabled = true; });
  try {
    const response = await fetch("/api/settings", {
      method: "PATCH",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(patch)
    });
    const result = await response.json();
    if (!response.ok) throw new Error(result.error);
    formsBeingEdited.delete(form);
    feedback.dataset.error = "false";
    feedback.textContent = success;
    void refresh();
  } catch (error) {
    feedback.dataset.error = "true";
    feedback.textContent = error.message;
  } finally {
    buttons.forEach(button => { button.disabled = false; });
  }
}

rateForm.addEventListener("input", () => formsBeingEdited.add(rateForm));
weightsForm.addEventListener("input", () => formsBeingEdited.add(weightsForm));
rateForm.addEventListener("submit", event => {
  event.preventDefault();
  const targetRps = rateInput.valueAsNumber;
  void apply({ targetRps }, rateForm, `목표를 ${formatRate(targetRps)}로 설정했습니다.`);
});
byId("pause").addEventListener("click", () => {
  void apply({ targetRps: 0 }, rateForm, "목표를 0 RPS로 설정했습니다.");
});
weightsForm.addEventListener("submit", event => {
  event.preventDefault();
  const apiWeights = Object.fromEntries(Object.entries(rows).map(([key, row]) => [key, row.input.valueAsNumber]));
  void apply({ apiWeights }, weightsForm, "API 가중치 설정을 변경했습니다.");
});
byId("reset-weights").addEventListener("click", () => {
  void apply({ apiWeights: null }, weightsForm, "k6 실행 JSON의 가중치를 사용합니다.");
});

void refresh();
setInterval(refresh, 1000);
