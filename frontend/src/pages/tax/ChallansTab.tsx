import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus } from "lucide-react";
import { useState } from "react";
import { Link } from "react-router-dom";
import { toast } from "sonner";
import { EmptyState, ErrorState, LoadingRows, StatusBadge } from "@/components/common";
import { ApiError, api, qs } from "@/lib/api";
import { Button, Card, CardHeader, Dialog, Field, Input, Select, Table, Td, Th } from "@/components/ui";
import { useAccounts } from "@/hooks/useAccounting";
import { useAuth } from "@/lib/auth";
import { formatINR, toPaise, paiseToString } from "@/lib/money";
import { latestEnded, periodsOf, taxYearOf, todayIso } from "@/lib/periods";
import { formatDate, humanize } from "@/lib/utils";
import { YearSelect, useRegistrations } from "./common";
import type { Entry } from "./WithholdingTab";

type Challan = { id: string; tax: string; periodEnd: string; heads: Record<string, string>; total: string; paidOn: string; referenceNo: string; bsrCode: string | null; journalId: string | null; journalStatus: string | null };
const HEADS: Record<string, string[]> = { GST: ["IGST", "CGST", "SGST", "REVERSE_CHARGE", "INTEREST", "LATE_FEE"], TDS: ["TAX", "INTEREST", "LATE_FEE"], TCS: ["TAX", "INTEREST", "LATE_FEE"], INCOME_TAX: ["ADVANCE_TAX", "SELF_ASSESSMENT", "INTEREST", "LATE_FEE"] };
const headName = (h: string) => (h.length <= 4 && h !== "TAX" ? h : humanize(h));
const taxName = (t: string) => (t === "INCOME_TAX" ? "Income tax" : t);

export function ChallansTab({ clientId }: { clientId: string }) {
  const { can } = useAuth();
  const [adding, setAdding] = useState(false);
  const list = useQuery({ queryKey: ["challans", clientId], queryFn: () => api.get<Challan[]>(`/challans?clientId=${clientId}`) });
  return (
    <Card>
      <CardHeader title="Tax payments" description="Record a challan after paying it on the official portal. It creates the payment journal." actions={can("TAX_WRITE") && <Button size="sm" onClick={() => setAdding(true)}><Plus className="h-4 w-4" /> Record challan</Button>} />
      {list.isError ? <ErrorState error={list.error} onRetry={() => list.refetch()} /> : (
        <Table>
          <thead><tr><Th>Paid on</Th><Th>Tax</Th><Th>For period ending</Th><Th>Breakup</Th><Th className="text-right">Total</Th><Th>Reference</Th><Th>Books</Th></tr></thead>
          <tbody>{list.isPending ? <LoadingRows cols={7} /> : list.data.map((c) => <tr key={c.id}><Td>{formatDate(c.paidOn)}</Td><Td>{taxName(c.tax)}</Td><Td>{formatDate(c.periodEnd)}</Td><Td className="text-xs text-muted">{Object.entries(c.heads).map(([h, v]) => `${headName(h)} ${formatINR(v)}`).join(" · ")}</Td>
            <Td className="text-right font-mono">{formatINR(c.total)}</Td><Td>{c.referenceNo}{c.bsrCode && <p className="text-xs text-muted">BSR {c.bsrCode}</p>}</Td><Td>{c.journalId && <Link to={`/accounting/journals/${c.journalId}`}><StatusBadge status={c.journalStatus ?? "DRAFT"} /></Link>}</Td></tr>)}</tbody>
        </Table>
      )}
      {list.data?.length === 0 && <EmptyState title="No challans recorded" />}
      {adding && <ChallanDialog clientId={clientId} onClose={() => setAdding(false)} />}
    </Card>
  );
}

function ChallanDialog({ clientId, onClose }: { clientId: string; onClose: () => void }) {
  const queryClient = useQueryClient();
  const accounts = useAccounts(clientId);
  const regs = useRegistrations(clientId);
  const [tax, setTax] = useState("GST");
  const [year, setYear] = useState(taxYearOf(todayIso()));
  const [end, setEnd] = useState("");
  const [heads, setHeads] = useState<Record<string, string>>({});
  const [v, setV] = useState({ paidOn: todayIso(), referenceNo: "", bsrCode: "", bankAccountId: "", gstRegistrationId: "" });
  const [picked, setPicked] = useState<string[]>([]);
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState(false);
  const periods = periodsOf(tax === "INCOME_TAX" ? "YEAR" : "MONTH", year), period = periods.find((p) => p.end === end) ?? latestEnded(periods, todayIso());
  const banks = (accounts.data ?? []).filter((a) => !a.group && a.active && (a.subtype === "BANK" || a.subtype === "CASH")).sort((a) => (a.subtype === "BANK" ? -1 : 1));
  const active = (regs.data ?? []).filter((r) => r.status === "ACTIVE");
  const withheld = tax === "TDS" || tax === "TCS";
  const due = useQuery({ queryKey: ["withholding", clientId, tax, "due", period.end], queryFn: () => api.get<Entry[]>(`/withholding${qs({ clientId, tax, from: `${year}-04-01`, to: period.end })}`), enabled: withheld });
  const open = (due.data ?? []).filter((e) => !e.challanId && Number(e.taxAmount) > 0);
  const pick = (id: string, on: boolean) => {
    const next = on ? [...picked, id] : picked.filter((x) => x !== id);
    setPicked(next);
    setHeads({ ...heads, TAX: paiseToString(((open.filter((e) => next.includes(e.id)).reduce((s, e) => s + (toPaise(e.taxAmount) ?? 0n), 0n) + 99n) / 100n) * 100n) }); // challans are paid in whole rupees
  };
  const total = Object.values(heads).reduce((s, x) => s + (toPaise(x) ?? 0n), 0n);
  const field = (k: "paidOn" | "referenceNo" | "bsrCode", label: string, type = "text", hint?: string) => <Field label={label} htmlFor={`c-${k}`} hint={hint} error={errors[k]}><Input id={`c-${k}`} type={type} value={v[k]} onChange={(e) => setV({ ...v, [k]: e.target.value })} aria-invalid={!!errors[k]} /></Field>;

  const save = async () => {
    setBusy(true);
    setErrors({});
    try {
      await api.post("/challans", { clientId, tax, gstRegistrationId: tax === "GST" ? v.gstRegistrationId || active[0]?.id || null : null, periodEnd: period.end, paidOn: v.paidOn || null, referenceNo: v.referenceNo.trim(), bsrCode: v.bsrCode.trim() || null, bankAccountId: v.bankAccountId || banks[0]?.id,
        heads: Object.fromEntries(Object.entries(heads).filter(([, x]) => x.trim()).map(([k, x]) => [k, x.replace(/,/g, "").trim()])), withholdingIds: withheld ? picked : null });
      for (const k of ["challans", "withholding", "accounting"]) void queryClient.invalidateQueries({ queryKey: [k] });
      toast.success("Challan recorded. Send its journal for approval.");
      onClose();
    } catch (e) {
      if (e instanceof ApiError && e.fieldErrors.length) setErrors(Object.fromEntries(e.fieldErrors.map((f) => [f.field, f.message])));
      else setErrors({ form: e instanceof Error ? e.message : "Could not save" });
    } finally { setBusy(false); }
  };

  return (
    <Dialog open wide onOpenChange={(o) => !o && onClose()} title="Record challan" description="Pay on the official portal first. TaxPilot never moves money."
      footer={<><Button variant="secondary" onClick={onClose}>Cancel</Button><Button loading={busy} onClick={save}>Record ₹{formatINR(paiseToString(total))}</Button></>}>
      <div className="grid gap-4 sm:grid-cols-2">
        <Field label="Tax" htmlFor="c-tax"><Select id="c-tax" value={tax} onChange={(e) => { setTax(e.target.value); setHeads({}); setPicked([]); setEnd(""); }}>{Object.keys(HEADS).map((t) => <option key={t} value={t}>{taxName(t)}</option>)}</Select></Field>
        <YearSelect id="c-year" value={year} onChange={(y) => { setYear(y); setEnd(""); }} />
        {periods.length > 1 && <Field label="For the month" htmlFor="c-period"><Select id="c-period" value={period.end} onChange={(e) => setEnd(e.target.value)}>{periods.map((p) => <option key={p.end} value={p.end}>{p.label}</option>)}</Select></Field>}
        {tax === "GST" && <Field label="GSTIN" htmlFor="c-reg" error={errors.gstRegistrationId}><Select id="c-reg" value={v.gstRegistrationId || active[0]?.id || ""} onChange={(e) => setV({ ...v, gstRegistrationId: e.target.value })}>{active.map((r) => <option key={r.id} value={r.id}>{r.gstin}</option>)}</Select></Field>}
        {withheld && <fieldset className="sm:col-span-full"><legend className="mb-1 text-xs font-medium text-muted">Entries this challan covers</legend>
          {open.length === 0 ? <p className="text-sm text-muted">Nothing waiting to be deposited.</p> : <div className="max-h-40 space-y-1 overflow-y-auto rounded-md border border-line p-2">{open.map((e) => <label key={e.id} className="flex items-center gap-2 text-sm"><input type="checkbox" className="h-4 w-4 accent-emerald" checked={picked.includes(e.id)} onChange={(x) => pick(e.id, x.target.checked)} /><span className="flex-1">{formatDate(e.eventDate)} · {e.party} · {e.section}</span><span className="font-mono">{formatINR(e.taxAmount)}</span></label>)}</div>}</fieldset>}
        {HEADS[tax].map((h) => <Field key={h} label={`${headName(h)} (₹)`} htmlFor={`c-${h}`} error={errors[`heads.${h}`]}><Input id={`c-${h}`} inputMode="decimal" className="font-mono" value={heads[h] ?? ""} onChange={(e) => setHeads({ ...heads, [h]: e.target.value })} /></Field>)}
        {field("paidOn", "Paid on", "date")}{field("referenceNo", "Challan number (CPIN/CIN)")}{tax !== "GST" && field("bsrCode", "BSR code", "text", "7 digits")}
        <Field label="Paid from" htmlFor="c-bank" error={errors.bankAccountId}><Select id="c-bank" value={v.bankAccountId || banks[0]?.id || ""} onChange={(e) => setV({ ...v, bankAccountId: e.target.value })}>{banks.map((a) => <option key={a.id} value={a.id}>{a.code} · {a.name}</option>)}</Select></Field>
        {(errors.heads || errors.form || errors.withholdingIds || errors.periodEnd) && <p role="alert" className="text-sm text-danger sm:col-span-full">{errors.heads ?? errors.form ?? errors.withholdingIds ?? errors.periodEnd}</p>}
      </div>
    </Dialog>
  );
}
