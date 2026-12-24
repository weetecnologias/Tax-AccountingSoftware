import { useQuery, useQueryClient } from "@tanstack/react-query";
import { RefreshCw, Upload } from "lucide-react";
import { useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { toast } from "sonner";
import { EmptyState, ErrorState, LoadingRows } from "@/components/common";
import { FormDialog, attempt } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Field, Select, Table, Td, Th, type BadgeTone } from "@/components/ui";
import { api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatINR, paiseToString, toPaise } from "@/lib/money";
import { latestEnded, periodsOf, taxYearOf, todayIso } from "@/lib/periods";
import { formatDate, humanize } from "@/lib/utils";
import { gstLink, MonthSelect, RegistrationSelect, YearSelect, useRegistrations } from "./common";

type Credit = { eligibility: string; reason: string | null; common: boolean; capitalGoods: boolean; partPrivate: boolean; claimed: boolean };
type Doc = { id: string; supplierGstin: string; supplierName: string | null; docType: string; docNumber: string; docDate: string; itcAvailable: boolean; itcReason: string | null; taxable: string; igst: string; cgst: string; sgst: string; matchStatus: string; matchNote: string | null;
  invoiceId: string | null; invoiceNumber: string | null; bookTax: string | null; manualMatch: boolean; imsAction: string; imsRemark: string | null; credit: Credit | null };
type BookOnly = { invoiceId: string; number: string; date: string; supplier: string; gstin: string | null; taxable: string; tax: string; credit: Credit };
type Reco = { matched: number; mismatch: number; probable: number; missingInBooks: number; missingIn2b: number; taxIn2b: string; taxMatched: string; docs: Doc[]; booksOnly: BookOnly[] };
type Overdue = { invoiceId: string; supplier: string; number: string; date: string; days: number; unpaid: string; creditToReverse: string };
const TONES: Record<string, BadgeTone> = { MATCHED: "success", MISMATCH: "danger", PROBABLE: "warning", MISSING_IN_BOOKS: "warning" };
const NAMES: Record<string, string> = { MATCHED: "Matched", MISMATCH: "Amounts differ", PROBABLE: "Probably the same", MISSING_IN_BOOKS: "Not in books" };

function CreditText({ credit: c }: { credit: Credit }) {
  return <><p>{humanize(c.eligibility)}</p>{c.common && <p className="text-xs text-muted">Shared with exempt supplies{c.capitalGoods ? ", capital goods" : ""}{c.partPrivate ? ", part private" : ""}</p>}{c.reason && <p className="text-xs text-muted">{c.reason}</p>}</>;
}

export function ReconciliationTab({ clientId }: { clientId: string }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const regs = useRegistrations(clientId);
  const [params] = useSearchParams();
  const [year, setYear] = useState(taxYearOf(params.get("to") ?? todayIso()));
  const [month, setMonth] = useState(params.get("to") ?? "");
  const [regId, setReg] = useState(params.get("reg") ?? "");
  const [filter, setFilter] = useState("");
  const [dialog, setDialog] = useState<{ kind: "import" } | { kind: "match" | "ims"; doc: Doc } | { kind: "itc"; invoiceId: string; number: string; credit: Credit } | null>(null);
  const active = (regs.data ?? []).filter((r) => r.status === "ACTIVE");
  const reg = active.find((r) => r.id === regId)?.id ?? active[0]?.id ?? "";
  const months = periodsOf("MONTH", year), end = (months.find((m) => m.end === month) ?? latestEnded(months, todayIso())).end, period = end.slice(0, 7);
  const reco = useQuery({ queryKey: ["gst", reg, period], queryFn: () => api.get<Reco>(`/gst/${reg}/reconciliation?period=${period}`), enabled: !!reg });
  const unpaid = useQuery({ queryKey: ["gst", reg, "unpaid"], queryFn: () => api.get<Overdue[]>(`/gst/${reg}/unpaid-suppliers?asOf=${todayIso()}`), enabled: !!reg });
  const refresh = () => queryClient.invalidateQueries({ queryKey: ["gst", reg] });
  if (regs.data && !active.length) return <Card><EmptyState title="No active GSTIN" description="Add the client's GST registration first." /></Card>;
  const d = reco.data, write = can("TAX_WRITE");
  const docs = d?.docs.filter((x) => !filter || x.matchStatus === filter) ?? [];

  const start = params.get("to") === end ? params.get("from") ?? `${period}-01` : `${period}-01`; // a quarter stays a quarter

  return (
    <div className="space-y-5">
      <p className="text-sm text-muted">Step 3 of 4 for GST: compare what suppliers reported with your purchases. <Link className="text-emerald hover:underline" to={gstLink(clientId, "returns", reg, { start, end })}>Back to all steps</Link></p>
      <Card className="flex flex-wrap items-end gap-3 p-5">
        <RegistrationSelect regs={active} value={reg} onChange={setReg} /><YearSelect value={year} onChange={(y) => { setYear(y); setMonth(""); }} /><MonthSelect year={year} value={end} onChange={setMonth} />
        {write && <><Button onClick={() => setDialog({ kind: "import" })}><Upload className="h-4 w-4" /> Upload GSTR-2B</Button>
          <Button variant="secondary" onClick={async () => { if (await attempt(() => api.post(`/gst/${reg}/rematch?period=${period}`), "Matched again with the current books")) refresh(); }}><RefreshCw className="h-4 w-4" /> Match again</Button></>}
      </Card>
      {reco.isError ? <Card><ErrorState error={reco.error} onRetry={() => reco.refetch()} /></Card> : (
        <>
          <div className="grid grid-cols-2 gap-3 md:grid-cols-6">
            {([["Matched", d?.matched], ["Amounts differ", d?.mismatch], ["Probably the same", d?.probable], ["Not in books", d?.missingInBooks], ["Not in GSTR-2B", d?.missingIn2b], ["Credit matched", d && `₹${formatINR(d.taxMatched)}`]] as const).map(([l, v]) => <Card key={l} className="p-4"><p className="text-lg font-semibold tabular-nums">{v ?? "–"}</p><p className="text-xs text-muted">{l}</p></Card>)}
          </div>
          <Card>
            <CardHeader title="Suppliers' invoices in GSTR-2B" actions={<Field label="Show" htmlFor="g-f"><Select id="g-f" value={filter} onChange={(e) => setFilter(e.target.value)}><option value="">All</option>{Object.entries(NAMES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</Select></Field>} />
            <Table>
              <thead><tr><Th>Supplier</Th><Th>Document</Th><Th className="text-right">Taxable</Th><Th className="text-right">Tax</Th><Th>In our books</Th><Th>Result</Th><Th>IMS</Th><Th /></tr></thead>
              <tbody>{reco.isPending ? <LoadingRows cols={8} /> : docs.map((x) => (
                <tr key={x.id}>
                  <Td><p className="font-medium">{x.supplierName ?? "—"}</p><p className="font-mono text-xs text-muted">{x.supplierGstin}</p></Td>
                  <Td><p>{x.docNumber}</p><p className="text-xs text-muted">{humanize(x.docType)} · {formatDate(x.docDate)}</p>{!x.itcAvailable && <Badge tone="danger">Credit not available{x.itcReason ? `: ${x.itcReason}` : ""}</Badge>}</Td>
                  <Td className="text-right font-mono">{formatINR(x.taxable)}</Td><Td className="text-right font-mono">{formatINR(paiseToString((toPaise(x.igst) ?? 0n) + (toPaise(x.cgst) ?? 0n) + (toPaise(x.sgst) ?? 0n)))}</Td>
                  <Td>{x.invoiceId ? <Link className="text-emerald hover:underline" to={`/accounting/invoices/${x.invoiceId}`}>{x.invoiceNumber}</Link> : "—"}{x.bookTax && <p className="font-mono text-xs text-muted">Tax {formatINR(x.bookTax)}</p>}{x.credit && (x.credit.eligibility !== "ELIGIBLE" || x.credit.common) && <CreditText credit={x.credit} />}</Td>
                  <Td><Badge tone={TONES[x.matchStatus]}>{NAMES[x.matchStatus] ?? humanize(x.matchStatus)}</Badge>{x.matchNote && <p className="mt-1 max-w-52 text-xs text-muted">{x.matchNote}</p>}</Td>
                  <Td>{x.imsAction === "NONE" ? <span className="text-muted">—</span> : humanize(x.imsAction)}</Td>
                  <Td className="text-right whitespace-nowrap">{write && <><Button size="sm" variant="ghost" onClick={() => setDialog({ kind: "match", doc: x })}>Match</Button><Button size="sm" variant="ghost" onClick={() => setDialog({ kind: "ims", doc: x })}>IMS</Button>{x.invoiceId && x.credit && !x.credit.claimed && <Button size="sm" variant="ghost" onClick={() => setDialog({ kind: "itc", invoiceId: x.invoiceId!, number: x.invoiceNumber ?? x.docNumber, credit: x.credit! })}>Credit</Button>}</>}</Td>
                </tr>))}</tbody>
            </Table>
            {d && docs.length === 0 && <EmptyState title="Nothing to show" description={d.docs.length ? undefined : "Download GSTR-2B as JSON from the GST portal and upload it here."} />}
          </Card>
          <Card>
            <CardHeader title="In our books, not in GSTR-2B" description="Credit on these is held back until the supplier reports them." />
            <Table>
              <thead><tr><Th>Supplier</Th><Th>Invoice</Th><Th className="text-right">Taxable</Th><Th className="text-right">Tax</Th><Th>Credit</Th><Th /></tr></thead>
              <tbody>{d?.booksOnly.map((x) => <tr key={x.invoiceId}><Td><p className="font-medium">{x.supplier}</p><p className="font-mono text-xs text-muted">{x.gstin ?? "No GSTIN"}</p></Td><Td><Link className="text-emerald hover:underline" to={`/accounting/invoices/${x.invoiceId}`}>{x.number}</Link><p className="text-xs text-muted">{formatDate(x.date)}</p></Td>
                <Td className="text-right font-mono">{formatINR(x.taxable)}</Td><Td className="text-right font-mono">{formatINR(x.tax)}</Td><Td><CreditText credit={x.credit} /></Td>
                <Td className="text-right">{write && !x.credit.claimed && <Button size="sm" variant="ghost" onClick={() => setDialog({ kind: "itc", invoiceId: x.invoiceId, number: x.number, credit: x.credit })}>Change credit</Button>}</Td></tr>)}</tbody>
            </Table>
            {d?.booksOnly.length === 0 && <p className="px-5 py-6 text-sm text-muted">None.</p>}
          </Card>
          {(unpaid.data?.length ?? 0) > 0 && <Card>
            <CardHeader title="Suppliers unpaid beyond the credit time limit" description="Credit taken on these must be reversed until the supplier is paid." />
            <Table><thead><tr><Th>Supplier</Th><Th>Invoice</Th><Th className="text-right">Days</Th><Th className="text-right">Unpaid</Th><Th className="text-right">Credit to reverse</Th></tr></thead>
              <tbody>{unpaid.data!.map((x) => <tr key={x.invoiceId}><Td>{x.supplier}</Td><Td><Link className="text-emerald hover:underline" to={`/accounting/invoices/${x.invoiceId}`}>{x.number}</Link> · {formatDate(x.date)}</Td><Td className="text-right">{x.days}</Td><Td className="text-right font-mono">{formatINR(x.unpaid)}</Td><Td className="text-right font-mono">{formatINR(x.creditToReverse)}</Td></tr>)}</tbody></Table>
          </Card>}
        </>
      )}
      {dialog?.kind === "import" && <FormDialog title={`Upload GSTR-2B for ${months.find((m) => m.end === end)?.label}`} description="The JSON file from Returns → GSTR-2B on the GST portal. Uploading again replaces this month." submitLabel="Upload and match" onClose={() => setDialog(null)}
        fields={[{ name: "file", label: "GSTR-2B JSON file", type: "file", accept: ".json", required: true }]}
        onSubmit={async (_, files) => { const fd = new FormData(); fd.append("file", files.file!); const r = await api.post<Reco>(`/gst/${reg}/gstr2b?period=${period}`, fd); await refresh(); toast.success(`${r.docs.length} documents read, ${r.matched} matched`); }} />}
      {dialog?.kind === "match" && <FormDialog title={`Match ${dialog.doc.docNumber}`} description="Choose the purchase invoice in our books, or leave blank to remove the match." submitLabel="Save" onClose={() => setDialog(null)} initial={{ invoiceId: dialog.doc.invoiceId ?? "" }}
        fields={[{ name: "invoiceId", label: "Purchase invoice", type: "select", options: [...(dialog.doc.invoiceId ? [{ value: dialog.doc.invoiceId, label: dialog.doc.invoiceNumber ?? "Current match" }] : []), ...(d?.booksOnly ?? []).map((b) => ({ value: b.invoiceId, label: `${b.number} · ${b.supplier} · ₹${formatINR(b.tax)} tax` }))] }]}
        onSubmit={async (v) => { await api.put(`/gst/inward/${dialog.doc.id}/match`, { invoiceId: v.invoiceId || null }); await refresh(); }} />}
      {dialog?.kind === "ims" && <FormDialog title={`IMS action for ${dialog.doc.docNumber}`} description="A record of your decision. Take the same action on the GST portal." onClose={() => setDialog(null)} initial={{ action: dialog.doc.imsAction, remark: dialog.doc.imsRemark ?? "" }}
        fields={[{ name: "action", label: "Action", type: "select", required: true, options: [["NONE", "No action"], ["ACCEPT", "Accept"], ["REJECT", "Reject"], ["PENDING", "Keep pending"]].map(([value, label]) => ({ value, label })) }, { name: "remark", label: "Remark", max: 300 }]}
        onSubmit={async (v) => { await api.put(`/gst/inward/${dialog.doc.id}/ims`, v); await refresh(); }} />}
      {dialog?.kind === "itc" && <FormDialog title={`Credit on ${dialog.number}`} onClose={() => setDialog(null)} initial={{ eligibility: dialog.credit.eligibility, reason: dialog.credit.reason ?? "", common: String(dialog.credit.common), capitalGoods: String(dialog.credit.capitalGoods), partPrivate: String(dialog.credit.partPrivate) }}
        fields={[{ name: "eligibility", label: "Input tax credit", type: "select", required: true, options: [["ELIGIBLE", "Eligible"], ["BLOCKED", "Blocked (section 17(5))"], ["INELIGIBLE", "Not for business use"]].map(([value, label]) => ({ value, label })) }, { name: "reason", label: "Reason", max: 300 },
          { name: "common", label: "Used for both taxable and exempt supplies", type: "checkbox", full: true, hint: "GSTR-3B then reverses the exempt share (Rules 42 and 43)", when: (v) => v.eligibility === "ELIGIBLE" },
          { name: "capitalGoods", label: "Capital goods", type: "checkbox", when: (v) => v.eligibility === "ELIGIBLE" && v.common === "true" }, { name: "partPrivate", label: "Partly for private use", type: "checkbox", when: (v) => v.eligibility === "ELIGIBLE" && v.common === "true" }]}
        onSubmit={async (v) => { await api.put(`/gst/itc/${dialog.invoiceId}`, { eligibility: v.eligibility, reason: v.reason, common: v.common === "true", capitalGoods: v.capitalGoods === "true", partPrivate: v.partPrivate === "true" }); await refresh(); }} />}
    </div>
  );
}
