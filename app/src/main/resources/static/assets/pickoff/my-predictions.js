import { read } from "./api.js";
import {
  element, matchupTitle, points, receiptDetail, receiptLabels, recordTime, settlementLabels, sideLabels
} from "./fixture-view.js";

const byId = id => document.getElementById(id);
const noStore = { cache: "no-store" };
const walletPath = "/api/v1/me/wallet/replenishment";
const available = byId("available-points");
const unsettled = byId("unsettled-points");
const grant = byId("point-grant");
const eligibility = byId("grant-eligibility");
const claim = byId("claim-points");
const walletFeedback = byId("wallet-feedback");
const retryWallet = byId("retry-wallet");
const history = byId("prediction-history");
const historyFeedback = byId("history-feedback");
const more = byId("more-predictions");
let member;
let profilePending = false;
let walletRead = 0;
let walletState;
let claimPending = false;
let claimTimer;
let historyPending = false;
let cursor;

function requireLogin(expired) {
  member = null;
  walletState = null;
  claimPending = false;
  ++walletRead;
  clearTimeout(claimTimer);
  clearWallet();
  history.replaceChildren();
  historyPending = false;
  cursor = null;
  byId("prediction-member").hidden = true;
  byId("prediction-account").hidden = true;
  byId("member-gate").hidden = false;
  byId("gate-message").textContent = expired ? "로그인이 만료됐습니다. 다시 로그인해 주세요."
    : "로그인하면 예측 내역과 보유 포인트를 확인할 수 있습니다.";
  byId("gate-login").hidden = false;
  byId("retry-member").hidden = true;
}

async function loadMember() {
  if (profilePending) return;
  profilePending = true;
  try {
    const profile = await read("/api/v1/me", noStore);
    if (member?.memberId === profile.memberId) {
      Object.assign(member, profile);
      await loadWallet();
      return;
    }
    member = profile;
    walletState = null;
    claimPending = false;
    clearWallet();
    cursor = null;
    history.replaceChildren();
    historyPending = false;
    more.hidden = true;
    byId("member-gate").hidden = true;
    const nickname = byId("prediction-member");
    nickname.textContent = nickname.title = profile.nickname;
    nickname.hidden = false;
    byId("prediction-account").hidden = false;
    await Promise.all([loadWallet(), loadHistory()]);
  } catch (error) {
    if (error.status === 401) requireLogin(Boolean(member));
    else if (!member) {
      byId("gate-message").textContent = "로그인 상태를 확인할 수 없습니다.";
      byId("retry-member").hidden = false;
    }
  } finally {
    profilePending = false;
  }
}

function clearWallet() {
  available.textContent = unsettled.textContent = "—";
  grant.hidden = retryWallet.hidden = true;
  walletFeedback.textContent = "";
}

function updateWallet(state) {
  walletState = state;
  available.textContent = points(state.balance);
  unsettled.textContent = points(state.unsettledPoints);
  grant.hidden = state.state === "DISABLED";
  claim.setAttribute("aria-disabled", String(state.state !== "ELIGIBLE"));
  if (state.nextClaimAt) eligibility.replaceChildren("다시 받을 수 있는 시각 ", recordTime(state.nextClaimAt));
  else eligibility.textContent = state.state === "ABOVE_LIMIT"
    ? "사용 가능 포인트와 미정산 투입 포인트의 합이 10P 이하면 받을 수 있습니다."
    : "50P를 받을 수 있습니다.";
  clearTimeout(claimTimer);
  if (state.nextClaimAt) {
    const remaining = Date.parse(state.nextClaimAt) - Date.now();
    if (remaining > 0) claimTimer = setTimeout(loadWallet, Math.min(remaining + 100, 2_147_483_647));
  }
  retryWallet.hidden = true;
}

async function loadWallet() {
  if (!member || claimPending) return;
  const ticket = ++walletRead;
  try {
    const next = await read(walletPath, noStore);
    if (ticket !== walletRead) return;
    updateWallet(next);
    if (walletFeedback.dataset.error === "true") walletFeedback.textContent = "";
    delete walletFeedback.dataset.error;
  } catch (error) {
    if (ticket !== walletRead) return;
    if (error.status === 401) return requireLogin(true);
    walletState = null;
    claim.setAttribute("aria-disabled", "true");
    walletFeedback.textContent = "포인트를 확인할 수 없습니다.";
    walletFeedback.dataset.error = "true";
    retryWallet.hidden = false;
  }
}

async function claimPoints() {
  if (claimPending || walletState?.state !== "ELIGIBLE" || !member) return;
  const owner = member;
  ++walletRead;
  claimPending = true;
  walletFeedback.textContent = "지급을 확인하는 중입니다.";
  claim.setAttribute("aria-disabled", "true");
  try {
    const state = await read(walletPath, {
      ...noStore, method: "POST", headers: { "X-CSRF-Token": member.csrfToken }
    });
    if (owner !== member) return;
    updateWallet(state);
    walletFeedback.textContent = state.state === "GRANTED" ? "50P를 받았습니다." : "현재 지급 상태를 확인해 주세요.";
    delete walletFeedback.dataset.error;
  } catch (error) {
    if (owner !== member) return;
    if (error.status === 401) return requireLogin(true);
    walletState = null;
    walletFeedback.textContent = "지급 결과를 확인하지 못했습니다. 포인트를 다시 확인해 주세요.";
    walletFeedback.dataset.error = "true";
    retryWallet.hidden = false;
  } finally {
    if (owner === member) claimPending = false;
  }
}

function predictionRow(pick, owner) {
  const item = element("li");
  const detail = element("details");
  const summary = element("summary");
  const name = element("span");
  name.append(element("strong", "prediction-name", matchupTitle(pick.homeTeamName, pick.awayTeamName)),
    element("small", "prediction-pick", (sideLabels[pick.side] ?? "선택 결과") + " · " + points(pick.stakePoints)));
  const stage = pick.status === "OPEN" ? settlementLabels[pick.settlementStage] ?? "정산 대기"
    : receiptLabels[pick.status] ?? "정산 완료";
  const chevron = element("span", "chevron");
  chevron.setAttribute("aria-hidden", "true");
  summary.append(name, element("b", "prediction-stage", stage), chevron);
  const receipt = element("div", "receipt-content");
  detail.append(summary, receipt);
  item.append(detail);

  async function loadReceipt() {
    if (!detail.open || owner !== member || receipt.getAttribute("aria-busy") === "true") return;
    receipt.setAttribute("aria-busy", "true");
    receipt.replaceChildren(element("p", "quiet", "예측 상세를 불러오는 중입니다."));
    try {
      const entry = await read("/api/v1/me/predictions/" + encodeURIComponent(pick.predictionId), noStore);
      if (owner === member) receipt.replaceChildren(receiptDetail(entry));
    } catch (error) {
      if (owner !== member) return;
      if (error.status === 401) return requireLogin(true);
      const message = element("p", "quiet", error.status === 404 ? "예측 상세를 찾을 수 없습니다." : "예측 상세를 불러올 수 없습니다.");
      const retry = element("button", "text-button", "다시 시도");
      retry.type = "button";
      retry.addEventListener("click", loadReceipt);
      receipt.replaceChildren(message, retry);
    } finally {
      receipt.removeAttribute("aria-busy");
    }
  }

  detail.addEventListener("toggle", loadReceipt);
  return item;
}

async function loadHistory() {
  if (!member || historyPending) return;
  const owner = member;
  historyPending = true;
  history.setAttribute("aria-busy", "true");
  more.setAttribute("aria-disabled", "true");
  historyFeedback.textContent = "예측 내역을 불러오는 중입니다.";
  const query = new URLSearchParams({ limit: "20" });
  if (cursor) query.set("cursor", cursor);

  try {
    const page = await read("/api/v1/me/predictions?" + query, noStore);
    if (owner !== member) return;
    if (page.nextCursor && page.nextCursor === cursor) throw new Error("Repeated cursor");
    const entries = page.items.map(pick => predictionRow(pick, owner));
    history.append(...entries);
    cursor = page.nextCursor;
    historyFeedback.textContent = history.children.length ? "" : "아직 접수한 예측이 없습니다.";
    if (document.activeElement === more && entries.length) {
      entries[0].querySelector("summary").focus({ preventScroll: true });
    }
    more.textContent = "예측 더 보기";
    more.hidden = !cursor;
  } catch (error) {
    if (owner !== member) return;
    if (error.status === 401) return requireLogin(true);
    historyFeedback.textContent = "예측 내역을 불러올 수 없습니다.";
    more.textContent = "다시 시도";
    more.hidden = false;
  } finally {
    if (owner === member) {
      historyPending = false;
      history.removeAttribute("aria-busy");
      more.removeAttribute("aria-disabled");
    }
  }
}

byId("retry-member").addEventListener("click", loadMember);
retryWallet.addEventListener("click", loadMember);
claim.addEventListener("click", claimPoints);
more.addEventListener("click", loadHistory);
window.addEventListener("pageshow", event => {
  if (event.persisted) void loadMember();
});
document.addEventListener("visibilitychange", () => {
  if (document.visibilityState === "visible") void loadMember();
});
void loadMember();
