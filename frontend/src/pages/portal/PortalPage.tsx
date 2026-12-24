import { useQuery, useQueryClient } from "@tanstack/react-query";
import { CheckCircle2, FileDown, KeyRound, LogOut, Upload } from "lucide-react";
import { useState } from "react";
import { Link, useNavigate } from "react-router-dom";
import { toast } from "sonner";
import { ConfirmDialog, ErrorState, Skeleton, StatusBadge } from "@/components/common";
import { FormDialog, attempt } from "@/components/form-dialog";
import { NotificationBell } from "@/components/notification-bell";
import { Badge, Button, Card, CardHeader } from "@/components/ui";
import { labelOf, useDocumentTypes } from "@/hooks/useReference";
import { api, downloadFile } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatDate, formatDateTime } from "@/lib/utils";
import { typeLabel } from "../tax/common";

export type DocRequest = { id: string; title: string; details: string | null; documentType: string | null; dueOn: string | null; status: "OPEN" | "SUBMITTED" | "CLOSED"; clientNote: string | null; reviewNote: string | null; files: number; createdAt: string };
export type SharedReturn = { filingId: string; type: string; gstin: string | null; periodStart: string; periodEnd: string; status: string; filedOn: string | null; referenceNo: string | null; sharedAt: string; decision: string | null; comment: string | null; decidedAt: string | null };
type Home = { clientName: string; firmName: string; requests: DocRequest[]; returns: SharedReturn[]; documents: { id: string; filename: string; documentType: string; status: string; uploadedAt: string; reviewComment: string | null }[]; dueDates: { title: string; dueDate: string }[] };

/** What the firm's client sees after signing in: what to send, what to confirm, what is due. */
export function PortalPage() {
  const { user, logout } = useAuth();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const types = useDocumentTypes();
  const home = useQuery({ queryKey: ["portal"], queryFn: () => api.get<Home>("/portal"), refetchInterval: 60_000 });
  const [upload, setUpload] = useState<DocRequest | "other" | null>(null);
  const [decide, setDecide] = useState<{ r: SharedReturn; confirm: boolean } | null>(null);
  const store = (h: Home) => queryClient.setQueryData(["portal"], h);
  const h = home.data;
  const open = h?.requests.filter((r) => r.status === "OPEN") ?? [];
  const download = (path: string, name: string) => attempt(() => downloadFile(path, name));
  const title = (r: SharedReturn) => `${typeLabel(r.type)}, ${formatDate(r.periodStart)} – ${formatDate(r.periodEnd)}`;

  return (
    <div className="min-h-screen">
      <header className="border-b border-line bg-white">
        <div className="mx-auto flex h-16 max-w-4xl items-center justify-between gap-3 px-4">
          <div className="min-w-0"><p className="truncate font-semibold text-primary">{h?.clientName ?? "TaxPilot"}</p><p className="truncate text-xs text-muted">{h ? `with ${h.firmName}` : ""}</p></div>
          <div className="flex items-center gap-1"><NotificationBell /><Link to="/change-password" className="rounded-md p-2 hover:bg-mint" aria-label="Change password" title="Change password"><KeyRound className="h-5 w-5" /></Link>
            <Button variant="ghost" onClick={async () => { await logout(); navigate("/login"); }}><LogOut className="h-4 w-4" /> Sign out</Button></div>
        </div>
      </header>
      <main className="mx-auto max-w-4xl space-y-5 px-4 py-6">
        {home.isError ? <ErrorState error={home.error} onRetry={() => home.refetch()} /> : !h ? <Skeleton className="h-64" /> : <>
          <div className="flex flex-wrap items-center justify-between gap-3"><h1 className="text-xl font-semibold text-primary">Hello, {user?.fullName.split(" ")[0]}</h1><Button onClick={() => setUpload("other")}><Upload className="h-4 w-4" /> Send a document</Button></div>
          <Card>
            <CardHeader title="Documents we need" description={open.length ? `${open.length} waiting for you` : "Nothing is waiting for you."} />
            <ul className="divide-y divide-line">{h.requests.map((r) => (
              <li key={r.id} className="flex flex-wrap items-center justify-between gap-3 px-5 py-4">
                <div className="min-w-0"><p className="font-medium">{r.title}</p><p className="text-sm text-muted">{[r.details, r.dueOn && `needed by ${formatDate(r.dueOn)}`].filter(Boolean).join(" · ")}</p>{r.status === "OPEN" && r.reviewNote && <p className="mt-1 text-sm text-danger">Please send again: {r.reviewNote}</p>}</div>
                {r.status === "CLOSED" ? <Badge tone="success">Received</Badge> : <div className="flex items-center gap-2">{r.status === "SUBMITTED" && <Badge tone="info">Being checked</Badge>}<Button size="sm" variant={r.status === "OPEN" ? "primary" : "secondary"} onClick={() => setUpload(r)}><Upload className="h-4 w-4" /> {r.status === "OPEN" ? "Upload" : "Add a file"}</Button></div>}
              </li>))}</ul>
          </Card>
          {h.returns.length > 0 && <Card>
            <CardHeader title="Returns to confirm" description="Read the figures before your accountant files them." />
            <ul className="divide-y divide-line">{h.returns.map((r) => (
              <li key={r.filingId} className="flex flex-wrap items-center justify-between gap-3 px-5 py-4">
                <div><p className="font-medium">{title(r)}</p><p className="text-sm text-muted">{r.gstin}{r.filedOn && ` · Filed ${formatDate(r.filedOn)}, ${r.referenceNo}`}</p>{r.decision && <p className="mt-1 text-sm text-muted">{r.decision === "CONFIRMED" ? "You confirmed this" : "You asked for a change"} on {formatDateTime(r.decidedAt)}{r.comment && `: “${r.comment}”`}</p>}</div>
                <div className="flex flex-wrap gap-2"><Button size="sm" variant="secondary" onClick={() => download(`/portal/returns/${r.filingId}/pdf`, `${r.type}.pdf`)}><FileDown className="h-4 w-4" /> Read</Button>
                  {!r.filedOn && r.decision !== "CONFIRMED" && <><Button size="sm" variant="secondary" onClick={() => setDecide({ r, confirm: false })}>Something is wrong</Button><Button size="sm" variant="success" onClick={() => setDecide({ r, confirm: true })}><CheckCircle2 className="h-4 w-4" /> Confirm</Button></>}</div>
              </li>))}</ul>
          </Card>}
          <div className="grid gap-5 md:grid-cols-2">
            <Card><CardHeader title="Coming due dates" /><ul className="divide-y divide-line text-sm">{h.dueDates.map((d, i) => <li key={i} className="flex justify-between gap-3 px-5 py-2.5"><span>{d.title}</span><span className="whitespace-nowrap text-muted">{formatDate(d.dueDate)}</span></li>)}{h.dueDates.length === 0 && <li className="px-5 py-4 text-muted">None.</li>}</ul></Card>
            <Card><CardHeader title="Documents you sent" /><ul className="divide-y divide-line text-sm">{h.documents.map((d) => <li key={d.id} className="px-5 py-2.5"><div className="flex items-center justify-between gap-3"><button type="button" className="min-w-0 cursor-pointer truncate text-left text-emerald hover:underline" onClick={() => download(`/portal/documents/${d.id}/download`, d.filename)}>{d.filename}</button><StatusBadge status={d.status} /></div><p className="text-xs text-muted">{labelOf(types.data, d.documentType)} · {formatDateTime(d.uploadedAt)}{d.reviewComment && ` · ${d.reviewComment}`}</p></li>)}{h.documents.length === 0 && <li className="px-5 py-4 text-muted">None yet.</li>}</ul></Card>
          </div>
        </>}
      </main>
      {upload && <FormDialog title={upload === "other" ? "Send a document" : upload.title} submitLabel="Send" onClose={() => setUpload(null)}
        fields={[...(upload === "other" ? [{ name: "documentType", label: "What is it?", type: "select" as const, required: true, options: types.data ?? [] }] : []), { name: "file", label: "File", type: "file", required: true, hint: "PDF, photo, Excel or CSV" }, { name: "note", label: "Note to your accountant", type: "textarea", max: 1000 }]}
        onSubmit={async (v, files) => { const fd = new FormData(); fd.append("file", files.file!); if (upload !== "other") fd.append("requestId", upload.id); else fd.append("documentType", v.documentType); if (v.note) fd.append("note", v.note); store(await api.post<Home>("/portal/documents", fd)); toast.success("Sent to your accountant"); }} />}
      {decide && <ConfirmDialog open onOpenChange={(o) => !o && setDecide(null)} title={decide.confirm ? "Confirm the return" : "Ask for a change"} description={title(decide.r)} confirmLabel={decide.confirm ? "Confirm" : "Send"} tone={decide.confirm ? "success" : "primary"} commentLabel={decide.confirm ? "Comment (optional)" : "What is wrong?"} commentRequired={!decide.confirm}
        onConfirm={async (comment) => store(await api.post<Home>(`/portal/returns/${decide.r.filingId}/decision`, { confirm: decide.confirm, comment: comment || null }))} />}
    </div>
  );
}
