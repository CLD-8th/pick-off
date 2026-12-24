import { read } from "./api.js";
import { element, points, recordTime } from "./fixture-view.js";

const table = document.getElementById("ranking-table");
const rows = document.getElementById("ranking-rows");
const asOf = document.getElementById("ranking-as-of");
const feedback = document.getElementById("ranking-feedback");
const retry = document.getElementById("retry-ranking");

async function loadRanking() {
  retry.disabled = true;
  feedback.textContent = "순위를 불러오는 중입니다.";
  try {
    const snapshot = await read("/api/v1/leaderboard");
    rows.replaceChildren(...snapshot.items.slice(0, 100).map(entry => {
      const row = element("tr");
      row.append(element("td", "", entry.rank + "위"), element("td", "", entry.nickname),
        element("td", "", points(entry.score)));
      return row;
    }));
    asOf.replaceChildren("집계 시각 ", recordTime(snapshot.asOf));
    asOf.hidden = false;
    table.hidden = rows.children.length === 0;
    feedback.textContent = table.hidden ? "집계된 순위가 없습니다." : "";
    if (document.activeElement === retry) {
      const destination = table.hidden ? feedback : document.getElementById("ranking-title");
      destination.tabIndex = -1;
      destination.focus({ preventScroll: true });
    }
    retry.hidden = true;
  } catch {
    feedback.textContent = "순위를 불러올 수 없습니다.";
    retry.hidden = false;
  } finally {
    retry.disabled = false;
  }
}

retry.addEventListener("click", loadRanking);
void loadRanking();
