import { useQuery } from "@tanstack/react-query";
import { Field, Select } from "@/components/ui";
import { api } from "@/lib/api";
import { periodsOf, taxYearOf, todayIso, yearLabel, type Period } from "@/lib/periods";
import type { GstRegistration } from "@/types/api";

export type Filing = {
  id: string; clientId: string; clientName: string; type: string; gstRegistrationId: string | null; gstin: string | null; periodStart: string; periodEnd: string; revisionNo: number; status: "DRAFT" | "IN_REVIEW" | "APPROVED" | "FILED";
  inputs: Record<string, string>;
  data: { figures?: { label: string; value: string }[]; sections?: { title: string; columns: { label: string; numeric: boolean }[]; rows: string[][]; note: string | null }[]; warnings?: string[]; blockers?: string[]; rules?: { id: string; name: string; version: number; status?: string }[] };
  provisional: boolean; preparedBy: string | null; preparedAt: string; approvedBy: string | null; approvedAt: string | null; selfApproved: boolean; reviewComment: string | null; filedOn: string | null; referenceNo: string | null;
  booksChanged: boolean; hasPortalFile: boolean; allowedActions: string[]; version: number;
};
export const TYPES: Record<string, { label: string; period: "MONTH" | "QUARTER" | "YEAR"; gst?: boolean }> = {
  GSTR1: { label: "GSTR-1", period: "MONTH", gst: true }, GSTR3B: { label: "GSTR-3B", period: "MONTH", gst: true }, GSTR9: { label: "GSTR-9 (annual)", period: "YEAR", gst: true },
  TDS_STATEMENT: { label: "TDS statement: residents", period: "QUARTER" }, TDS_SALARY: { label: "TDS statement: salaries", period: "QUARTER" }, TDS_NON_RESIDENT: { label: "TDS statement: non-residents", period: "QUARTER" }, TCS_STATEMENT: { label: "TCS statement", period: "QUARTER" }, DEPRECIATION: { label: "Depreciation schedule", period: "YEAR" },
  INCOME_TAX: { label: "Income tax computation", period: "YEAR" }, TAX_AUDIT: { label: "Tax audit working (3CD)", period: "YEAR" }, CMA: { label: "CMA data for a bank loan", period: "YEAR" },
};
export const typeLabel = (t: string) => TYPES[t]?.label ?? t;

export const useRegistrations = (clientId: string) => useQuery({ queryKey: ["client", clientId, "gst"], queryFn: () => api.get<GstRegistration[]>(`/clients/${clientId}/gst-registrations`) });

/** Keeps the GSTIN and the period when moving between the GST screens. */
export const gstLink = (clientId: string, tab: "returns" | "reconciliation", reg: string, p: Pick<Period, "start" | "end">) => `/tax?clientId=${clientId}&tab=${tab}&reg=${reg}&from=${p.start}&to=${p.end}`;

export const recentYears = () => { const y = taxYearOf(todayIso()); return [y + 1, y, y - 1, y - 2, y - 3]; };

export function YearSelect({ value, onChange, id = "year" }: { value: number; onChange: (y: number) => void; id?: string }) {
  return <Field label="Financial year" htmlFor={id} className="w-36"><Select id={id} value={value} onChange={(e) => onChange(Number(e.target.value))}>{recentYears().map((y) => <option key={y} value={y}>{yearLabel(y)}</option>)}</Select></Field>;
}
export function MonthSelect({ year, value, onChange, id = "month" }: { year: number; value: string; onChange: (end: string) => void; id?: string }) {
  return <Field label="Month" htmlFor={id} className="w-36"><Select id={id} value={value} onChange={(e) => onChange(e.target.value)}>{periodsOf("MONTH", year).map((p) => <option key={p.end} value={p.end}>{p.label}</option>)}</Select></Field>;
}
export function RegistrationSelect({ regs, value, onChange, id = "gstin" }: { regs: GstRegistration[]; value: string; onChange: (v: string) => void; id?: string }) {
  return <Field label="GSTIN" htmlFor={id} className="w-64"><Select id={id} value={value} onChange={(e) => onChange(e.target.value)}>{regs.map((r) => <option key={r.id} value={r.id}>{r.gstin} · {r.stateName}</option>)}</Select></Field>;
}
