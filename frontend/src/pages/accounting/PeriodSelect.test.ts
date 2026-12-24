import { describe, expect, it } from "vitest";
import type { Period } from "@/types/accounting";
import { periodPresets } from "./PeriodSelect";

const year = (fy: string, startYear: number, firstMonth: number): Period[] => Array.from({ length: 12 }, (_, i) => {
  const m = firstMonth - 1 + i, y = startYear + Math.floor(m / 12), mm = (m % 12) + 1;
  const two = String(mm).padStart(2, "0");
  return { financialYear: fy, periodNumber: i + 1, startDate: `${y}-${two}-01`, endDate: `${y}-${two}-${new Date(Date.UTC(y, mm, 0)).getUTCDate()}` } as Period;
});

describe("report periods", () => {
  it("follows the client's own financial year", () => {
    const [group] = periodPresets(year("2026-27", 2026, 4));
    expect(group.presets).toHaveLength(1 + 2 + 4 + 12);
    expect(group.presets[0]).toMatchObject({ from: "2026-04-01", to: "2027-03-31" });
    expect(group.presets[2]).toMatchObject({ label: "Half-year 2 (Oct 2026 – Mar 2027)", from: "2026-10-01", to: "2027-03-31" });
    expect(group.presets[6]).toMatchObject({ from: "2027-01-01", to: "2027-03-31" });
    const [calendar] = periodPresets(year("2026-27", 2026, 1));
    expect(calendar.presets[3]).toMatchObject({ label: "Quarter 1 (Jan 2026 – Mar 2026)" });
  });
  it("puts the newest year first", () => {
    expect(periodPresets([...year("2025-26", 2025, 4), ...year("2026-27", 2026, 4)]).map((g) => g.year)).toEqual(["2026-27", "2025-26"]);
  });
});
