import { useQuery, useQueryClient } from "@tanstack/react-query";
import { AlertTriangle, ArrowLeft, FileDown, OctagonAlert, Share2 } from "lucide-react";
import { useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { toast } from "sonner";
import { ConfirmDialog, DetailList, ErrorState, PageHeader, Skeleton, StatusBadge } from "@/components/common";
import { FormDialog, attempt } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Dialog, Table, Td, Th } from "@/components/ui";
import { api, downloadFile, saveBlob } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatINR } from "@/lib/money";
import { todayIso } from "@/lib/periods";
import { cn, formatDate, formatDateTime } from "@/lib/utils";
import { gstLink, typeLabel, type Filing } from "./common";
import { RETURN_INPUTS, fromInputs, toInputs } from "./inputs";

const isMoney = (v: string) => /^-?\d+\.\d{2}$/.test(v);

export function ReturnPage() {
  const { id = "" } = useParams();
  const { can } = useAuth();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const q = useQuery({ queryKey: ["return", id], queryFn: () => api.get<Filing>(`/returns/${id}`) });
  const [dialog, setDialog] = useState<"inputs" | "submit" | "approve" | "reopen" | "filed" | "delete" | null>(null);
  const [busy, setBusy] = useState("");
  const [draft, setDraft] = useState<Draft | null>(null);
  if (q.isError) return <ErrorState error={q.error} onRetry={() => q.refetch()} />;
  if (q.isPending) return <Skeleton className="h-96" />;
  const f = q.data, name = `${typeLabel(f.type)}, ${formatDate(f.periodStart)} – ${formatDate(f.periodEnd)}`;
  const has = (a: string) => f.allowedActions.includes(a);
  const store = (n: Filing) => { queryClient.setQueryData(["return", n.id], n); void queryClient.invalidateQueries({ queryKey: ["returns"] }); void queryClient.invalidateQueries({ queryKey: ["work"] }); if (n.id !== id) navigate(`/returns/${n.id}`, { replace: true }); };
  const prepare = async (inputs: Record<string, string>) => store(await api.put<Filing>("/returns", { clientId: f.clientId, type: f.type, gstRegistrationId: f.gstRegistrationId, periodStart: f.periodStart, periodEnd: f.periodEnd, inputs }));
  const run = async (key: string, action: () => Promise<unknown>, done?: string) => { setBusy(key); await attempt(action, done); setBusy(""); };
  const fields = RETURN_INPUTS[f.type] ?? [];
  const { figures = [], sections = [], warnings = [], blockers = [], rules = [] } = f.data;
  const editable = has("RECALCULATE") || has("REVISE");

  return (
    <div>
      <PageHeader title={typeLabel(f.type)} description={`${f.clientName}${f.gstin ? ` · ${f.gstin}` : ""} · ${formatDate(f.periodStart)} – ${formatDate(f.periodEnd)}`}
        actions={<>
          <Link to={f.type === "GSTR1" || f.type === "GSTR3B" ? gstLink(f.clientId, "returns", f.gstRegistrationId!, { start: f.periodStart, end: f.periodEnd }) : `/tax?clientId=${f.clientId}`}><Button variant="secondary"><ArrowLeft className="h-4 w-4" /> Returns</Button></Link>
          {(["PDF", "XLSX"] as const).map((x) => <Button key={x} variant="secondary" loading={busy === x} onClick={() => run(x, () => downloadFile(`/returns/${id}/export?format=${x}`, `${f.type}.${x.toLowerCase()}`))}><FileDown className="h-4 w-4" /> {x === "XLSX" ? "Excel" : x}</Button>)}
          {f.type === "INCOME_TAX" && can("TAX_WRITE") && can("CLIENT_PII_READ") && ["ITR-1", "ITR-4"].includes(figures.find((x) => x.label === "Return form")?.value ?? "") && <Button variant="secondary" loading={busy === "itr"} onClick={() => run("itr", async () => setDraft(await api.post<Draft>(`/returns/${id}/itr-draft`)))}><FileDown className="h-4 w-4" /> ITR draft</Button>}
          {f.hasPortalFile && <Button variant="secondary" disabled={!["APPROVED", "FILED"].includes(f.status)} title={["APPROVED", "FILED"].includes(f.status) ? f.type.startsWith("TDS") ? "Check this file in the File Validation Utility first" : "Upload this file on the GST portal" : "Available after approval"} loading={busy === "JSON"} onClick={() => run("JSON", () => downloadFile(`/returns/${id}/export?format=JSON`, `${f.type}.${f.type.startsWith("TDS") ? "txt" : "json"}`))}><FileDown className="h-4 w-4" /> Portal file</Button>}
        </>} />
      <Card className="mb-5 flex flex-wrap items-center justify-between gap-3 px-5 py-4">
        <div className="flex flex-wrap items-center gap-2"><StatusBadge status={f.status} />{f.revisionNo > 0 && <Badge>Revision {f.revisionNo}</Badge>}{f.provisional && <Badge tone="warning">Provisional: rules not approved</Badge>}{f.selfApproved && <Badge tone="warning">Self-approved</Badge>}</div>
        <div className="flex flex-wrap gap-2">
          {has("DELETE") && <Button size="sm" variant="secondary" className="text-danger" onClick={() => setDialog("delete")}>Delete</Button>}
          {editable && fields.length > 0 && <Button size="sm" variant="secondary" onClick={() => setDialog("inputs")}>{has("REVISE") ? "Revise with other details" : "Add other details"}</Button>}
          {editable && <Button size="sm" variant="secondary" loading={busy === "calc"} onClick={() => run("calc", () => prepare(f.inputs), "Calculated from the current books")}>{has("REVISE") ? "Prepare a revision" : "Recalculate"}</Button>}
          {has("SUBMIT") && <Button size="sm" onClick={() => setDialog("submit")}>Send for approval</Button>}
          {has("REOPEN") && <Button size="sm" variant="secondary" className="text-danger" onClick={() => setDialog("reopen")}>Send back</Button>}
          {has("APPROVE") && <Button size="sm" variant="success" onClick={() => setDialog("approve")}>Approve</Button>}
          {["APPROVED", "FILED"].includes(f.status) && can("TAX_WRITE") && <Button size="sm" variant="secondary" loading={busy === "share"} onClick={() => run("share", () => api.post(`/client-access/returns/${id}/share`), "Shared. The client can read and confirm it in the client portal.")}><Share2 className="h-4 w-4" /> Share with client</Button>}
          {has("RECORD_FILED") && <Button size="sm" onClick={() => setDialog("filed")}>Record filing</Button>}
        </div>
      </Card>
      {f.booksChanged && <Notice tone="warning">The books or the tax rules changed after this was calculated. {editable ? "Recalculate it before going on." : "Send it back and recalculate, or prepare a revision."}</Notice>}
      {f.reviewComment && f.status === "DRAFT" && <Notice tone="danger">Sent back: “{f.reviewComment}”</Notice>}
      {blockers.map((b) => <Notice key={b} tone="danger">{b}</Notice>)}
      {warnings.map((w) => <Notice key={w} tone="warning">{w}</Notice>)}
      {figures.length > 0 && <div className="mb-5 grid grid-cols-2 gap-3 md:grid-cols-4">{figures.map((x) => <Card key={x.label} className="p-4"><p className="font-mono text-lg font-semibold tabular-nums">{isMoney(x.value) ? `₹${formatINR(x.value)}` : x.value}</p><p className="text-xs text-muted">{x.label}</p></Card>)}</div>}
      <div className="space-y-5">
        {sections.map((s) => (
          <Card key={s.title}>
            <CardHeader title={s.title} description={s.note ?? undefined} />
            <Table>
              <thead><tr>{s.columns.map((c, i) => <Th key={i} className={c.numeric ? "text-right" : undefined}>{c.label}</Th>)}</tr></thead>
              <tbody>{s.rows.length === 0 ? <tr><Td colSpan={s.columns.length} className="text-muted">Nil</Td></tr> : s.rows.map((row, i) => <tr key={i}>{row.map((v, n) => <Td key={n} className={cn("py-2", s.columns[n]?.numeric && "text-right font-mono tabular-nums")}>{s.columns[n]?.numeric && isMoney(v) ? formatINR(v) : v}</Td>)}</tr>)}</tbody>
            </Table>
          </Card>
        ))}
        <Card className="p-5"><DetailList items={[
          { label: "Prepared by", value: `${f.preparedBy ?? ""} · ${formatDateTime(f.preparedAt)}` }, { label: "Approved by", value: f.approvedBy ? `${f.approvedBy} · ${formatDateTime(f.approvedAt)}` : "—" },
          { label: "Filed on the portal", value: f.filedOn ? `${formatDate(f.filedOn)} · ${f.referenceNo}` : "Not recorded" },
          { label: "Rules used", value: rules.length ? rules.map((r) => <Link key={r.id} to={`/tax-rules/${r.id}`} className="block text-emerald hover:underline">{r.name} (version {r.version})</Link>) : "—" },
        ]} /></Card>
      </div>
      {dialog === "inputs" && <FormDialog title="Other details" description="Facts the books do not hold. Blank means nil." submitLabel="Save and calculate" fields={fields} initial={fromInputs(f.inputs)} onClose={() => setDialog(null)} onSubmit={(v) => prepare(toInputs(v))} />}
      {draft && <DraftDialog draft={draft} onClose={() => setDraft(null)} />}
      {dialog === "filed" && <FormDialog title="Record filing" description="File it on the official portal first, then copy the acknowledgement here. TaxPilot does not file by itself." submitLabel="Record" onClose={() => setDialog(null)} initial={{ filedOn: todayIso() }}
        fields={[{ name: "filedOn", label: "Filed on", type: "date", required: true }, { name: "referenceNo", label: "Acknowledgement number (ARN)", required: true, max: 100 }]}
        onSubmit={async (v) => { store(await api.post<Filing>(`/returns/${id}/filed`, v)); toast.success("Filing recorded"); }} />}
      {(dialog === "submit" || dialog === "approve" || dialog === "reopen" || dialog === "delete") && (
        <ConfirmDialog open onOpenChange={(o) => !o && setDialog(null)} title={{ submit: "Send for approval", approve: "Approve return", reopen: "Send back", delete: "Delete draft" }[dialog]}
          description={{ submit: `${name}. A reviewer is notified.`, approve: `${name}. The figures are locked and credits used are carried forward.`, reopen: "It becomes a draft again so that it can be corrected.", delete: "The draft is removed. It can be prepared again from the books." }[dialog]}
          confirmLabel={{ submit: "Send", approve: "Approve", reopen: "Send back", delete: "Delete" }[dialog]} tone={dialog === "approve" ? "success" : dialog === "submit" ? "primary" : "danger"}
          commentLabel={dialog === "reopen" ? "Reason" : dialog === "approve" ? "Comment (optional)" : undefined} commentRequired={dialog === "reopen"}
          onConfirm={async (reason) => {
            if (dialog === "delete") { await api.del(`/returns/${id}`); void queryClient.invalidateQueries({ queryKey: ["returns"] }); navigate(`/tax?clientId=${f.clientId}`); return; }
            store(await api.post<Filing>(`/returns/${id}/${dialog}`, dialog === "submit" ? undefined : { reason: reason || null }));
          }} />
      )}
    </div>
  );
}

type Draft = { form: string; assessmentYear: string; missing: string[]; schemaProblems: string[]; emptyFields: string[]; file: unknown };

/** The file follows the department's layout but cannot be uploaded, so the dialog says what is left to do. */
function DraftDialog({ draft: d, onClose }: { draft: Draft; onClose: () => void }) {
  const save = () => saveBlob(new Blob([JSON.stringify(d.file, null, 2)], { type: "application/json" }), `${d.form}-AY${d.assessmentYear}-DRAFT-not-for-upload.json`);
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()} title={`Draft ${d.form}, assessment year ${d.assessmentYear}`} description="In the Income Tax Department's file layout, for checking. It is not for upload: complete and file the return in the department's own utility."
      footer={<><Button variant="secondary" onClick={onClose}>Close</Button><Button onClick={save}><FileDown className="h-4 w-4" /> Download draft</Button></>}>
      <p className="text-sm font-medium">Still to be filled in</p>
      {d.missing.length === 0 ? <p className="text-sm text-muted">Nothing.</p> : <ul className="mt-1 list-disc space-y-1 pl-5 text-sm">{d.missing.map((m) => <li key={m}>{m}</li>)}</ul>}
      {d.emptyFields.length > 0 && <details className="mt-4 text-sm"><summary className="cursor-pointer font-medium">Required fields left empty in the file ({d.emptyFields.length})</summary><ul className="mt-1 list-disc space-y-1 break-all pl-5 text-muted">{d.emptyFields.map((m) => <li key={m}>{m}</li>)}</ul></details>}
      {d.schemaProblems.length > 0 && <><p className="mt-4 text-sm font-medium">Values the form does not accept</p><ul className="mt-1 list-disc space-y-1 pl-5 text-sm">{d.schemaProblems.map((m) => <li key={m}>{m}</li>)}</ul></>}
    </Dialog>
  );
}

function Notice({ tone, children }: { tone: "warning" | "danger"; children: React.ReactNode }) {
  const Icon = tone === "danger" ? OctagonAlert : AlertTriangle;
  return <p role={tone === "danger" ? "alert" : undefined} className={cn("mb-3 flex items-start gap-2 rounded-md px-4 py-3 text-sm", tone === "danger" ? "bg-danger-soft text-danger" : "bg-warning-soft text-[#8a5a12]")}><Icon className="mt-0.5 h-4 w-4 shrink-0" aria-hidden /><span>{children}</span></p>;
}
