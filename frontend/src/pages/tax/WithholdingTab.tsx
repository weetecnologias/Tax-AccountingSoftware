import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus, Trash2 } from "lucide-react";
import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import { toast } from "sonner";
import { ConfirmDialog, EmptyState, ErrorState, LoadingRows, StatusBadge } from "@/components/common";
import { FormDialog, type Values } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Field, Select, Table, Td, Th } from "@/components/ui";
import { api, qs } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatINR } from "@/lib/money";
import { latestEnded, periodsOf, taxYearOf, todayIso } from "@/lib/periods";
import { formatDate } from "@/lib/utils";
import { useParties } from "../accounting/PartiesTab";
import type { RuleSummary } from "../rules/TaxRulesPage";
import { YearSelect } from "./common";
import { DeductorButton, EmployeesCard, NonResidentsCard } from "./TdsPeople";

export type Entry = { id: string; kind: "RESIDENT" | "SALARY" | "NON_RESIDENT"; party: string; pan: string | null; ruleCode: string; section: string; eventDate: string; amount: string; taxedAmount: string; rate: string; taxAmount: string; note: string | null; challanId: string | null; challanNo: string | null; journalId: string | null; journalStatus: string | null };
type Preview = { section: string; rate: string; taxedAmount: string; taxAmount: string; net: string; reason: string; panAvailable: boolean; paidThisYear: string; provisional: boolean };

export function WithholdingTab({ clientId }: { clientId: string }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const [tax, setTax] = useState<"TDS" | "TCS">("TDS");
  const [year, setYear] = useState(taxYearOf(todayIso()));
  const [end, setEnd] = useState("");
  const [adding, setAdding] = useState(false);
  const [deleting, setDeleting] = useState<Entry | null>(null);
  const quarters = periodsOf("QUARTER", year), current = quarters.find((q) => q.start <= todayIso() && q.end >= todayIso());
  const q = quarters.find((x) => x.end === end) ?? current ?? latestEnded(quarters, todayIso());
  const entries = useQuery({ queryKey: ["withholding", clientId, tax, q.end], queryFn: () => api.get<Entry[]>(`/withholding${qs({ clientId, tax, from: q.start, to: q.end })}`) });
  const rules = useQuery({ queryKey: ["tax-rules", tax, ""], queryFn: () => api.get<RuleSummary[]>(`/tax-rules?category=${tax}`) });
  const parties = useParties(clientId);
  const refresh = () => queryClient.invalidateQueries({ queryKey: ["withholding", clientId] });
  const total = (entries.data ?? []).reduce((s, e) => s + Math.round(Number(e.taxAmount) * 100), 0);
  const undeposited = (entries.data ?? []).filter((e) => !e.challanId).reduce((s, e) => s + Math.round(Number(e.taxAmount) * 100), 0);

  return (
    <div className="space-y-5">
    <Card>
      <CardHeader title={tax === "TDS" ? "Tax deducted at source" : "Tax collected at source"} description={`This quarter ₹${formatINR((total / 100).toFixed(2))}, of which ₹${formatINR((undeposited / 100).toFixed(2))} is not deposited yet.`}
        actions={can("TAX_WRITE") && <div className="flex gap-2">{tax === "TDS" && <DeductorButton clientId={clientId} />}<Button size="sm" onClick={() => setAdding(true)}><Plus className="h-4 w-4" /> Record {tax === "TDS" ? "deduction" : "collection"}</Button></div>} />
      <div className="flex flex-wrap gap-3 border-b border-line p-4">
        <Field label="Tax" htmlFor="wh-tax" className="w-28"><Select id="wh-tax" value={tax} onChange={(e) => setTax(e.target.value as "TDS")}><option>TDS</option><option>TCS</option></Select></Field>
        <YearSelect value={year} onChange={(y) => { setYear(y); setEnd(""); }} />
        <Field label="Quarter" htmlFor="wh-q" className="w-48"><Select id="wh-q" value={q.end} onChange={(e) => setEnd(e.target.value)}>{quarters.map((x) => <option key={x.end} value={x.end}>{x.label}</option>)}</Select></Field>
      </div>
      {entries.isError ? <ErrorState error={entries.error} onRetry={() => entries.refetch()} /> : (
        <Table>
          <thead><tr><Th>Date</Th><Th>Party</Th><Th>Section</Th><Th className="text-right">Amount</Th><Th className="text-right">Rate</Th><Th className="text-right">Tax</Th><Th>Books</Th><Th>Deposited</Th><Th /></tr></thead>
          <tbody>{entries.isPending ? <LoadingRows cols={9} /> : entries.data.map((e) => (
            <tr key={e.id}>
              <Td className="whitespace-nowrap">{formatDate(e.eventDate)}</Td><Td><p className="font-medium">{e.party} {e.kind !== "RESIDENT" && <Badge>{e.kind === "SALARY" ? "Salary" : "Non-resident"}</Badge>}</p><p className="font-mono text-xs text-muted">{e.pan ?? <span className="text-danger">No PAN</span>}</p></Td>
              <Td>{e.section}{e.note && <p className="max-w-52 text-xs text-muted">{e.note}</p>}</Td><Td className="text-right font-mono">{formatINR(e.amount)}</Td><Td className="text-right">{e.rate}%</Td><Td className="text-right font-mono">{formatINR(e.taxAmount)}</Td>
              <Td>{e.journalId ? <Link to={`/accounting/journals/${e.journalId}`}><StatusBadge status={e.journalStatus ?? "DRAFT"} /></Link> : "—"}</Td><Td>{e.challanNo ?? <Badge tone="warning">No</Badge>}</Td>
              <Td>{can("TAX_WRITE") && !e.challanId && <Button size="icon" variant="ghost" aria-label={`Delete entry for ${e.party}`} onClick={() => setDeleting(e)}><Trash2 className="h-4 w-4" /></Button>}</Td>
            </tr>))}</tbody>
        </Table>
      )}
      {entries.data?.length === 0 && <EmptyState title="No entries in this quarter" />}
      {adding && <FormDialog title={tax === "TDS" ? "Record a deduction" : "Record a collection"} description="The rate, the threshold and earlier payments this year are applied from the tax rules. A draft journal is created." onClose={() => setAdding(false)} submitLabel="Record" initial={{ eventDate: todayIso() }}
        fields={[{ name: "partyId", label: tax === "TDS" ? "Paid to" : "Received from", type: "select", required: true, options: (parties.data ?? []).filter((p) => p.active).map((p) => ({ value: p.id, label: p.name })) },
          { name: "ruleCode", label: "Nature of payment", type: "select", required: true, options: (rules.data ?? []).filter((r) => r.kind === "RATE_THRESHOLD").map((r) => ({ value: r.code, label: r.name })) },
          { name: "eventDate", label: "Date of payment or credit, whichever is earlier", type: "date", required: true }, { name: "amount", label: "Amount without GST (₹)", type: "amount", required: true }]}
        onSubmit={async (v) => { await api.post("/withholding", { clientId, tax, ...v }); await refresh(); toast.success("Recorded. Send its journal for approval."); }}>
        {(v) => <Result clientId={clientId} tax={tax} values={v} />}
      </FormDialog>}
      {deleting && <ConfirmDialog open onOpenChange={(o) => !o && setDeleting(null)} title="Delete entry" description={`₹${formatINR(deleting.taxAmount)} for ${deleting.party}. Its unposted journal is cancelled.`} confirmLabel="Delete" tone="danger" onConfirm={async () => { await api.del(`/withholding/${deleting.id}`); await refresh(); }} />}
    </Card>
    {tax === "TDS" && <><EmployeesCard clientId={clientId} /><NonResidentsCard clientId={clientId} /></>}
    </div>
  );
}

function Result({ clientId, tax, values }: { clientId: string; tax: string; values: Values }) {
  const [settled, setSettled] = useState(values);
  useEffect(() => { const t = setTimeout(() => setSettled(values), 350); return () => clearTimeout(t); }, [values]);
  const ready = !!settled.partyId && !!settled.ruleCode && !!settled.eventDate && /^\d[\d,]*(\.\d{1,2})?$/.test(settled.amount);
  const p = useQuery({ queryKey: ["withholding-preview", clientId, tax, settled], queryFn: () => api.post<Preview>("/withholding/preview", { clientId, tax, ...settled, amount: settled.amount.replace(/,/g, "") }), enabled: ready, retry: false });
  if (!ready) return null;
  if (p.isError) return <p className="text-sm text-danger">{p.error.message}</p>;
  if (!p.data) return <p className="text-sm text-muted">Calculating…</p>;
  const d = p.data;
  return (
    <div className="rounded-md bg-mint p-3 text-sm">
      <p className="font-semibold">Tax ₹{formatINR(d.taxAmount)} at {d.rate}% · {tax === "TDS" ? "pay" : "collect"} ₹{formatINR(d.net)}</p>
      <p className="mt-0.5 text-xs text-muted">Section {d.section}. {d.reason} Earlier this year: ₹{formatINR(d.paidThisYear)}.</p>
      {!d.panAvailable && <p className="mt-1 text-xs text-danger">The party has no PAN, so the higher rate applies.</p>}
      {d.provisional && <p className="mt-1 text-xs text-[#8a5a12]">The rate has not been approved in Tax rules yet.</p>}
    </div>
  );
}
