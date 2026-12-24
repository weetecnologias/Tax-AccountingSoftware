import { describe, expect, it } from "vitest";
import { latestEnded, periodsOf, taxYearOf, yearLabel } from "./periods";

describe("tax periods", () => {
  it("runs April to March across the calendar year", () => {
    const m = periodsOf("MONTH", 2027);
    expect(m).toHaveLength(12);
    expect(m[0]).toEqual({ start: "2027-04-01", end: "2027-04-30", label: "Apr 2027" });
    expect(m[10]).toEqual({ start: "2028-02-01", end: "2028-02-29", label: "Feb 2028" });
    expect(periodsOf("QUARTER", 2026)[3]).toMatchObject({ start: "2027-01-01", end: "2027-03-31" });
    expect(periodsOf("YEAR", 2026)[0]).toMatchObject({ start: "2026-04-01", end: "2027-03-31", label: "FY 2026-27" });
  });
  it("finds the tax year and the last ended period", () => {
    expect(taxYearOf("2026-03-31")).toBe(2025);
    expect(taxYearOf("2026-04-01")).toBe(2026);
    expect(yearLabel(2099)).toBe("2099-00");
    expect(latestEnded(periodsOf("MONTH", 2026), "2026-12-24").label).toBe("Nov 2026");
    expect(latestEnded(periodsOf("MONTH", 2026), "2026-04-02").label).toBe("Apr 2026");
  });
});
