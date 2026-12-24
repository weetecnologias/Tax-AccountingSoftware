import { Field, Select } from "@/components/ui";
import type { Period } from "@/types/accounting";
import { usePeriods } from "@/hooks/useAccounting";

type Preset = { value: string; label: string; from: string; to: string };
const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];
const month = (iso: string) => `${MONTHS[Number(iso.slice(5, 7)) - 1]} ${iso.slice(0, 4)}`;

/** Whole year, half-years, quarters and months of each financial year in the client's books, newest year first. */
export function periodPresets(periods: Period[]): { year: string; presets: Preset[] }[] {
  const years = [...new Set(periods.map((p) => p.financialYear))].sort().reverse();
  return years.map((year) => {
    const of = periods.filter((p) => p.financialYear === year).sort((a, b) => a.periodNumber - b.periodNumber);
    const block = (size: number, name: (i: number) => string): Preset[] => of.length % size ? [] : Array.from({ length: of.length / size }, (_, i) => {
      const a = of[i * size], b = of[i * size + size - 1];
      return { value: `${a.startDate}|${b.endDate}`, label: `${name(i)}${size === 1 ? "" : ` (${month(a.startDate)} – ${month(b.startDate)})`}`, from: a.startDate, to: b.endDate };
    });
    return { year, presets: [
      { value: `${of[0].startDate}|${of[of.length - 1].endDate}`, label: "Whole year", from: of[0].startDate, to: of[of.length - 1].endDate },
      ...block(6, (i) => `Half-year ${i + 1}`), ...block(3, (i) => `Quarter ${i + 1}`), ...block(1, (i) => month(of[i].startDate)),
    ] };
  });
}

/** Fills the dates of a report. Reports with asOf only use the end date. */
export function PeriodSelect({ clientId, from, to, asOf, onPick }: { clientId: string; from?: string; to: string; asOf?: boolean; onPick: (from: string, to: string) => void }) {
  const periods = usePeriods(clientId);
  const groups = periodPresets(periods.data ?? []);
  const all = groups.flatMap((g) => g.presets);
  const current = all.find((p) => p.to === to && (asOf || p.from === from))?.value ?? "";
  return (
    <Field label="Period" htmlFor="period-preset">
      <Select id="period-preset" value={current} onChange={(e) => { const p = all.find((x) => x.value === e.target.value); if (p) onPick(p.from, p.to); }}>
        <option value="">Other dates</option>
        {groups.map((g) => <optgroup key={g.year} label={g.year}>{g.presets.map((p) => <option key={p.value} value={p.value}>{asOf ? `End of ${p.label.toLowerCase().replace(/\b(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)\b/g, (m) => m[0].toUpperCase() + m.slice(1))}` : p.label}</option>)}</optgroup>)}
      </Select>
    </Field>
  );
}
