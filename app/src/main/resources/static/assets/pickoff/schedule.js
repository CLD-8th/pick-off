import { read } from "./api.js";

const isoKstDate = new Intl.DateTimeFormat("sv-SE", { timeZone: "Asia/Seoul" });
const formatScheduleDate = new Intl.DateTimeFormat("ko-KR", {
  timeZone: "Asia/Seoul", month: "long", day: "numeric", weekday: "short"
});
const maxCalendarDays = 31;
const dayMs = 86_400_000;

function calendarDay(value) {
  return new Date(value + "T00:00:00Z");
}

export function dateInKst(instant) {
  return isoKstDate.format(instant);
}

export function untilNextKstDay(day, now) {
  return Date.parse(day + "T00:00:00+09:00") + dayMs - now;
}

export function rangeForPeriod(period, day) {
  if (period === "today") return { fromDate: day, toDate: day };
  const first = calendarDay(day);
  const last = calendarDay(day);
  if (period === "week") {
    first.setUTCDate(first.getUTCDate() - (first.getUTCDay() + 6) % 7);
    last.setTime(first.getTime());
    last.setUTCDate(last.getUTCDate() + 6);
  } else {
    first.setUTCDate(1);
    last.setUTCMonth(last.getUTCMonth() + 1, 0);
  }
  return { fromDate: first.toISOString().slice(0, 10), toDate: last.toISOString().slice(0, 10) };
}

export function scheduleDate(value) {
  return formatScheduleDate.format(typeof value === "string" ? calendarDay(value) : value);
}

export function validDay(value) {
  if (typeof value !== "string" || !/^[1-9][0-9]{3}-[0-9]{2}-[0-9]{2}$/.test(value)) return false;
  const parsed = calendarDay(value);
  return Number.isFinite(parsed.getTime()) && parsed.toISOString().slice(0, 10) === value;
}

export function rangeError(fromDate, toDate) {
  if (!validDay(fromDate) || !validDay(toDate)) return "시작 날짜와 종료 날짜를 모두 지정해 주세요.";
  if (fromDate > toDate) return "종료 날짜는 시작 날짜와 같거나 이후여야 합니다.";
  const daysBetween = (calendarDay(toDate) - calendarDay(fromDate)) / dayMs;
  return daysBetween >= maxCalendarDays ? "기간은 시작일과 종료일을 포함해 최대 31일입니다." : "";
}

export async function getSchedule(range, isCurrent = () => true) {
  const fixtures = [];
  const { fromDate, toDate } = range;
  const query = new URLSearchParams(fromDate === toDate ? { date: fromDate } : { fromDate, toDate });
  query.set("limit", "100");
  let cursor = null;
  do {
    if (cursor) query.set("cursor", cursor);
    const result = await read("/api/v1/fixtures?" + query);
    if (!isCurrent()) return fixtures;
    fixtures.push(...result.items);
    if (result.nextCursor && result.nextCursor === cursor) throw new Error("Repeated schedule cursor");
    cursor = result.nextCursor;
  } while (cursor);
  return fixtures;
}
