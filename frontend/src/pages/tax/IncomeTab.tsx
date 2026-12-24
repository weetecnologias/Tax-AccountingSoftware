import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus, Trash2, Upload } from "lucide-react";
import { useState } from "react";
import { toast } from "sonner";
import { EmptyState, ErrorState, LoadingRows } from "@/components/common";
import { FormDialog, attempt, blankToNull } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Table, Td, Th } from "@/components/ui";
import { api, qs } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatINR } from "@/lib/money";
import { taxYearOf, todayIso } from "@/lib/periods";
import { humanize } from "@/lib/utils";
import { YearSelect } from "./common";

type Line = { id: string; source: string; category: string; payer: string; payerTan: string | null; amount: string; taxDeducted: string; remark: string | null; accepted: boolean };
const SOURCES = [["AIS", "AIS"], ["26AS", "Form 26AS"], ["FORM16", "Form 16"], ["FORM16A", "Form 16A"]].map(([value, label]) => ({ value, label }));
const CATEGORIES = ["SALARY", "INTEREST", "DIVIDEND", "RENT", "PROFESSIONAL", "CONTRACT", "COMMISSION", "SALE_OF_SECURITIES", "SALE_OF_PROPERTY", "BUSINESS_RECEIPTS", "OTHER"].map((value) => ({ value, label: humanize(value) }));

export function IncomeTab({ clientId }: { clientId: string }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const [year, setYear] = useState(taxYearOf(todayIso()));
  const [dialog, setDialog] = useState<"add" | "import" | Line | null>(null);
  const list = useQuery({ queryKey: ["tax-statements", clientId, year], queryFn: () => api.get<Line[]>(`/tax-statements${qs({ clientId, startYear: year })}`) });
  const refresh = () => queryClient.invalidateQueries({ queryKey: ["tax-statements", clientId] });
  const write = can("TAX_WRITE");
  const credit = (list.data ?? []).filter((l) => l.accepted && l.source === "26AS").reduce((s, l) => s + Math.round(Number(l.taxDeducted) * 100), 0);
  return (
    <Card>
      <CardHeader title="Income reported to the department" description={`Accepted lines are compared with the income tax computation. Tax credit in 26AS: ₹${formatINR((credit / 100).toFixed(2))}.`}
        actions={<div className="flex items-end gap-2"><YearSelect value={year} onChange={setYear} />{write && <><Button variant="secondary" onClick={() => setDialog("import")}><Upload className="h-4 w-4" /> Import</Button><Button onClick={() => setDialog("add")}><Plus className="h-4 w-4" /> Add line</Button></>}</div>} />
      {list.isError ? <ErrorState error={list.error} onRetry={() => list.refetch()} /> : (
        <Table>
          <thead><tr><Th>Source</Th><Th>Kind</Th><Th>Payer</Th><Th className="text-right">Amount</Th><Th className="text-right">Tax deducted</Th><Th>Client agrees</Th><Th /></tr></thead>
          <tbody>{list.isPending ? <LoadingRows cols={7} /> : list.data.map((l) => <tr key={l.id}><Td>{SOURCES.find((s) => s.value === l.source)?.label}</Td><Td>{humanize(l.category)}</Td><Td>{l.payer}{l.payerTan && <p className="font-mono text-xs text-muted">{l.payerTan}</p>}</Td><Td className="text-right font-mono">{formatINR(l.amount)}</Td><Td className="text-right font-mono">{formatINR(l.taxDeducted)}</Td>
            <Td>{l.accepted ? <Badge tone="success">Yes</Badge> : <Badge tone="warning">Disputed</Badge>}{l.remark && <p className="text-xs text-muted">{l.remark}</p>}</Td>
            <Td className="text-right whitespace-nowrap">{write && <><Button size="sm" variant="ghost" onClick={() => setDialog(l)}>Review</Button><Button size="icon" variant="ghost" aria-label={`Delete ${l.payer}`} onClick={async () => { if (await attempt(() => api.del(`/tax-statements/${l.id}`), "Line removed")) refresh(); }}><Trash2 className="h-4 w-4" /></Button></>}</Td></tr>)}</tbody>
        </Table>
      )}
      {list.data?.length === 0 && <EmptyState title="Nothing entered for this year" description="Download AIS or Form 26AS from the income tax portal and enter it here." />}
      {dialog === "add" && <FormDialog title="Add a line" onClose={() => setDialog(null)} initial={{ source: "26AS" }}
        fields={[{ name: "source", label: "Source", type: "select", required: true, options: SOURCES }, { name: "category", label: "Kind of income", type: "select", required: true, options: CATEGORIES }, { name: "payer", label: "Payer", required: true, max: 200 }, { name: "payerTan", label: "Payer's TAN", max: 10 }, { name: "amount", label: "Amount (₹)", type: "amount", required: true }, { name: "taxDeducted", label: "Tax deducted (₹)", type: "amount" }]}
        onSubmit={async (v) => { await api.post("/tax-statements", { ...blankToNull(v), payerTan: v.payerTan.toUpperCase(), clientId, startYear: year }); await refresh(); }} />}
      {dialog === "import" && <FormDialog title="Import lines" description="A CSV file with the headings category,payer,payer_tan,amount,tax_deducted. Importing again replaces that source for the year." submitLabel="Import" onClose={() => setDialog(null)} initial={{ source: "26AS" }}
        fields={[{ name: "source", label: "Source", type: "select", required: true, options: SOURCES }, { name: "file", label: "CSV file", type: "file", accept: ".csv", required: true, hint: `Categories: ${CATEGORIES.map((c) => c.value).join(", ")}` }]}
        onSubmit={async (v, f) => { const fd = new FormData(); fd.append("file", f.file!); fd.append("clientId", clientId); fd.append("startYear", String(year)); fd.append("source", v.source); const r = await api.post<Line[]>("/tax-statements/import", fd); await refresh(); toast.success(`${r.filter((l) => l.source === v.source).length} lines imported`); }} />}
      {dialog && typeof dialog === "object" && <FormDialog title={dialog.payer} description={`${humanize(dialog.category)} · ₹${formatINR(dialog.amount)}`} onClose={() => setDialog(null)} initial={{ accepted: String(dialog.accepted), remark: dialog.remark ?? "" }}
        fields={[{ name: "accepted", label: "The client agrees with this line", type: "checkbox" }, { name: "remark", label: "Remark", max: 300, hint: "Say why, if the client disagrees" }]}
        onSubmit={async (v) => { await api.put(`/tax-statements/${dialog.id}/review`, { accepted: v.accepted === "true", remark: v.remark || null }); await refresh(); }} />}
    </Card>
  );
}
