/** Tax periods as ISO dates, without time zones. */
const iso = (y: number, m: number, d: number) => `${y}-${String(m).padStart(2, "0")}-${String(d).padStart(2, "0")}`;
const lastDay = (y: number, m: number) => new Date(Date.UTC(y, m, 0)).getUTCDate();

export type Period = { start: string; end: string; label: string };
const MONTH_NAMES = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

/** The April-to-March year containing the date. */
export function taxYearOf(date: string): number {
  const [y, m] = date.split("-").map(Number);
  return m >= 4 ? y : y - 1;
}
export const todayIso = () => new Intl.DateTimeFormat("en-CA", { timeZone: "Asia/Kolkata" }).format(new Date());
export const yearLabel = (start: number) => `${start}-${String((start + 1) % 100).padStart(2, "0")}`;

export function periodsOf(kind: "MONTH" | "QUARTER" | "YEAR", startYear: number): Period[] {
  if (kind === "YEAR") return [{ start: iso(startYear, 4, 1), end: iso(startYear + 1, 3, 31), label: `FY ${yearLabel(startYear)}` }];
  const size = kind === "MONTH" ? 1 : 3;
  return Array.from({ length: 12 / size }, (_, i) => {
    const at = (n: number): [number, number] => { const m = 3 + n; return [startYear + Math.floor(m / 12), (m % 12) + 1]; };
    const [y1, m1] = at(i * size), [y2, m2] = at(i * size + size - 1);
    return { start: iso(y1, m1, 1), end: iso(y2, m2, lastDay(y2, m2)), label: size === 1 ? `${MONTH_NAMES[m1 - 1]} ${y1}` : `Q${i + 1} (${MONTH_NAMES[m1 - 1]}–${MONTH_NAMES[m2 - 1]} ${y2})` };
  });
}
/** The latest period that has ended by the date, or the first one of the year. */
export function latestEnded(periods: Period[], today: string): Period {
  return [...periods].reverse().find((p) => p.end < today) ?? periods[0];
}
