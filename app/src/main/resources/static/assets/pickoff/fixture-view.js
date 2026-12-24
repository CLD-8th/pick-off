import { scheduleDate } from "./schedule.js";

const formatKstStamp = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul", year: "numeric", month: "2-digit", day: "2-digit",
  hour: "2-digit", minute: "2-digit", hourCycle: "h23"
});
const formatTime = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul", hour: "2-digit", minute: "2-digit", hourCycle: "h23"
});
const formatPoints = new Intl.NumberFormat("ko-KR");

export const sideLabels = { HOME: "홈 승", DRAW: "무승부", AWAY: "원정 승" };

export const receiptLabels = { OPEN: "접수 완료", WON: "적중", LOST: "미적중", VOID: "환불", REFUNDED: "환불" };
export const settlementLabels = {
  AWAITING_MATCH: "경기 대기", VERIFYING_RESULT: "경기 결과 확인 중", ON_HOLD: "정산 보류",
  PAYOUT_PENDING: "반환 대기", SETTLED: "정산 완료"
};
const holdLabels = {
  AWAITING_CONFIRMATION: "공식 결과 확인 대기", MISSING_SCORE: "종료 점수 미확인",
  SCORE_CONFLICT: "점수 불일치", MISSING_MATCH: "경기 정보 미확인",
  FEED_DELAY: "공식 경기 데이터 지연", INTERRUPTED: "경기 중단", MANUAL_RESULT_UNVERIFIED: "수동 경기 결과 미확인"
};

export function element(tag, className, value) {
  const result = document.createElement(tag);
  if (className) result.className = className;
  if (value != null) result.textContent = value;
  return result;
}

export function points(value) {
  if (value == null || (typeof value === "number" && !Number.isSafeInteger(value))) return "—";
  return formatPoints.format(BigInt(value)) + "P";
}

export function time(value) {
  return value ? formatTime.format(new Date(value)) : "미정";
}

export function teamName(team) {
  return team?.name ?? "팀 미정";
}

export function matchupTitle(homeTeamName, awayTeamName) {
  if (!homeTeamName && !awayTeamName) return "대진 미확인";
  return (homeTeamName || "홈 팀 미정") + " vs " + (awayTeamName || "원정 팀 미정");
}

export function scoreText(score) {
  if (score?.homeGoals == null || score?.awayGoals == null) return null;
  return score.homeGoals + " : " + score.awayGoals;
}

function marketBasis(market) {
  return market.basis === "INCLUDING_OVERTIME" ? "연장 포함 최종 승자" : "정규시간 예상 결과";
}

export function oddsFields(market, editable) {
  const fields = element(editable ? "fieldset" : "div", "odds");
  if (editable) fields.append(element("legend", "sr-only", marketBasis(market)));
  for (const [side, name] of Object.entries(sideLabels)) {
    if (!market.odds?.[side] || (market.basis === "INCLUDING_OVERTIME" && side === "DRAW")) continue;
    const choice = element(editable ? "label" : "span");
    if (editable) {
      const radio = element("input");
      radio.type = "radio";
      radio.name = "side";
      radio.value = side;
      radio.required = true;
      choice.append(radio);
    }
    const [whole, fraction = ""] = market.odds[side].split(".");
    const price = whole + "." + fraction.replace(/0+$/, "").padEnd(2, "0");
    choice.append(element("span", "", name), element("b", "", price));
    fields.append(choice);
  }
  return fields;
}

export function receiptSummary(pick) {
  const receipt = element("div", "pick-row");
  const summary = element("span");
  summary.append(element("strong", "", receiptLabels[pick.status] ?? "예측 내역"),
    element("small", "", (sideLabels[pick.side] ?? "선택 결과") + " · " + points(pick.stakePoints)));
  receipt.append(summary, element("b", "", pick.settledPoints == null ? "반환 확정 전" : points(pick.settledPoints)));
  return receipt;
}

export function recordTime(value) {
  const formatted = element("time", "record-time", formatKstStamp.format(new Date(value)) + " KST");
  formatted.dateTime = value;
  return formatted;
}

export function receiptDetail(receipt, fixtureTitle) {
  const view = element("section", "receipt-detail");
  const round = receipt.roundNo + "회차";
  view.append(element("h3", "", fixtureTitle ? fixtureTitle + " " + round : round));
  const facts = element("dl", "receipt-facts");
  function add(label, value) {
    if (value == null) return;
    const row = element("div");
    const fact = element("dd");
    fact.append(value);
    row.append(element("dt", "", label), fact);
    facts.append(row);
  }
  add("내 선택", sideLabels[receipt.side] ?? "선택 미확인");
  add("투입액", points(receipt.stakePoints));
  add("적용 배당", receipt.appliedOdds);
  add("반환액", receipt.settledPoints == null ? "확정 전" : points(receipt.settledPoints));
  add("정산 상태", settlementLabels[receipt.settlementStage] ?? receiptLabels[receipt.status]);
  add("접수 시각", receipt.placedAt && recordTime(receipt.placedAt));
  add("정산 시각", receipt.settledAt && recordTime(receipt.settledAt));
  if (receipt.settlementStage === "ON_HOLD") {
    add("보류 사유", holdLabels[receipt.holdReason] ?? "결과 확인 필요");
    add("다음 확인", receipt.nextCheckAt && recordTime(receipt.nextCheckAt));
    add("환불 가능 시각", receipt.refundEligibleAt && recordTime(receipt.refundEligibleAt));
  }
  if (receipt.result) {
    const { decision, winner, scoreHome, scoreAway, decidedAt } = receipt.result;
    const score = scoreText({ homeGoals: scoreHome, awayGoals: scoreAway });
    add("회차 판정", decision === "VOID" ? "환불" : [sideLabels[winner], score].filter(Boolean).join(" · ") || "결과 확정");
    if (decision === "FINAL" && winner === "DRAW" && receipt.status === "VOID"
        && receipt.sealedRound?.market.basis === "INCLUDING_OVERTIME") add("반환 사유", "최종 무승부 · 투입 포인트 전액 반환");
    add("판정 시각", decidedAt && recordTime(decidedAt));
  }
  view.append(facts);
  const sealed = receipt.sealedRound;
  if (sealed?.market.roundNo === receipt.roundNo) {
    const panel = element("section", "receipt-snapshot");
    const market = sealed.market;
    panel.append(element("h4", "", receipt.roundNo + "회차 마감 기록"));
    for (const [label, stamp] of [["접수 마감", market.closesAt], ["마감 기록 시각", market.closedAt]]) {
      if (!stamp) continue;
      const line = element("p", "", label + " ");
      line.append(recordTime(stamp));
      panel.append(line);
    }
    if (market.basis === "INCLUDING_OVERTIME") panel.append(element("p", "", marketBasis(market)));
    if (market.bookmaker) panel.append(element("p", "", "배당 출처 " + market.bookmaker));
    if (Object.keys(market.odds).length) panel.append(oddsFields(market, false));
    const preview = fixturePreview({
      preview: sealed.preview, market: sealed.market, home: { name: "홈" }, away: { name: "원정" }
    }, "마감 당시 프리뷰");
    if (preview) panel.append(preview);
    view.append(panel);
  }
  return view;
}

function standingPreview(data, detail) {
  const teams = element("div", "preview-team-grid");
  const results = { W: "승", D: "무", L: "패" };
  for (const side of ["home", "away"]) {
    const standing = data[side];
    const team = element("div", "preview-team");
    team.append(element("h4", "", teamName(detail[side])),
      element("p", "", standing.position + "위 · 승점 " + standing.points));
    if (standing.recentForm) {
      const form = standing.recentForm.toUpperCase().replace(/[ ,|-]/g, "");
      const label = /^[WDL]+$/.test(form) ? Array.from(form, result => results[result]).join(" ") : standing.recentForm;
      team.append(element("p", "preview-note", "최근 " + label));
    }
    teams.append(team);
  }
  return teams;
}

function meetingsPreview(data) {
  if (!data.matches.length) return element("p", "preview-note", "확인된 맞대결 기록이 없습니다.");
  const matches = element("ol", "preview-matches");
  for (const match of data.matches) {
    const row = element("li");
    const day = element("time", "", match.date.replaceAll("-", "."));
    day.dateTime = match.date;
    const result = element("div", "preview-result");
    result.append(element("span", "", match.homeName), element("strong", "", match.homeScore + " : " + match.awayScore),
      element("span", "", match.awayName));
    row.append(day, result);
    matches.append(row);
  }
  return matches;
}

function lineupPreview(data, detail) {
  const teams = element("div", "preview-team-grid");
  for (const side of ["home", "away"]) {
    const lineup = data[side];
    const team = element("div", "preview-team");
    team.append(element("h4", "", teamName(detail[side])));
    if (lineup.formation) team.append(element("p", "preview-note", lineup.formation));
    const players = element("ul", "preview-players");
    for (const player of lineup.startingXi) {
      const row = element("li");
      if (player.number) row.append(element("span", "preview-number", player.number));
      row.append(element("span", "", player.name));
      if (player.position) row.append(element("small", "", player.position));
      players.append(row);
    }
    team.append(players);
    teams.append(team);
  }
  return teams;
}

export function fixturePreview(detail, titleText = "경기 프리뷰") {
  if (!detail.preview) return null;
  const preview = element("section", "fixture-preview");
  preview.setAttribute("aria-label", titleText);
  preview.append(element("h3", "", titleText));
  const { standings, h2h, lineups } = detail.preview;
  const parts = [
    ["리그 순위", standings, standingPreview, ""],
    ["최근 맞대결", h2h, meetingsPreview, h2h?.data ? h2h.data.matches.length + "경기" : ""],
    ["선발 명단", lineups, lineupPreview, lineups?.state === "CONFIRMED" ? "확정" : "예상"]
  ];
  const published = parts.filter(([, section]) => section?.data != null);
  if (!published.length) return null;
  for (const [name, section, render, label] of published) {
    const item = element("details", "preview-section");
    const summary = element("summary", "", name);
    if (label) summary.append(element("span", "preview-status", label));
    item.append(summary, render(section.data, detail));
    item.open = section === published[0][1];
    if (section?.checkedAt) {
      const checked = new Date(section.checkedAt);
      const stamp = element("time", "preview-checked",
        scheduleDate(checked) + " " + time(section.checkedAt) + " KST 확인");
      stamp.dateTime = section.checkedAt;
      item.append(stamp);
    }
    preview.append(item);
  }
  return preview;
}
