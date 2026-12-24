import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus } from "lucide-react";
import { useState } from "react";
import { Link } from "react-router-dom";
import { toast } from "sonner";
import { ConfirmDialog, ErrorState, Skeleton } from "@/components/common";
import { FormDialog, attempt, blankToNull } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader } from "@/components/ui";
import { labelOf, useDocumentTypes } from "@/hooks/useReference";
import { api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatDate, formatDateTime } from "@/lib/utils";
import type { DocRequest, SharedReturn } from "../../portal/PortalPage";
import { typeLabel } from "../../tax/common";

type Login = { id: string; email: string; fullName: string; active: boolean; lastLoginAt: string | null };
type Overview = { logins: Login[]; requests: DocRequest[]; returns: SharedReturn[] };
const HINT = "12+ characters with upper-case, lower-case and a digit. The client must change it at first sign-in.";

/** The firm's side of the client portal. */
export function PortalTab({ clientId, closed }: { clientId: string; closed: boolean }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const types = useDocumentTypes();
  const [dialog, setDialog] = useState<"login" | "request" | { reset: Login } | { reject: DocRequest } | null>(null);
  const q = useQuery({ queryKey: ["client-access", clientId], queryFn: () => api.get<Overview>(`/client-access/${clientId}`) });
  if (q.isError) return <ErrorState error={q.error} onRetry={() => q.refetch()} />;
  if (!q.data) return <Skeleton className="h-64" />;
  const store = (o: Overview) => queryClient.setQueryData(["client-access", clientId], o);
  const o = q.data, manage = can("CLIENT_WRITE") && !closed, ask = can("DOCUMENT_UPLOAD") && !closed;
  const review = (id: string, body: object) => api.post<Overview>(`/client-access/requests/${id}/review`, body).then(store);
  return (
    <div className="space-y-5">
      <Card>
        <CardHeader title="Client logins" description="The client signs in at the same address and sees only its own documents, returns and due dates." actions={manage && <Button size="sm" onClick={() => setDialog("login")}><Plus className="h-4 w-4" /> Add login</Button>} />
        <ul className="divide-y divide-line">{o.logins.map((l) => <li key={l.id} className="flex flex-wrap items-center justify-between gap-3 px-5 py-3"><div><p className="font-medium">{l.fullName} {!l.active && <Badge tone="danger">Off</Badge>}</p><p className="text-xs text-muted">{l.email} · last sign-in {formatDateTime(l.lastLoginAt)}</p></div>
          {manage && <div className="flex gap-1"><Button size="sm" variant="ghost" onClick={() => setDialog({ reset: l })}>Reset password</Button><Button size="sm" variant="ghost" onClick={() => attempt(async () => store(await api.post<Overview>(`/client-access/${clientId}/logins/${l.id}`, { active: !l.active })), l.active ? "Login switched off" : "Login switched on")}>{l.active ? "Switch off" : "Switch on"}</Button></div>}</li>)}
          {o.logins.length === 0 && <li className="px-5 py-6 text-sm text-muted">No logins yet.</li>}</ul>
      </Card>
      <Card>
        <CardHeader title="Documents asked for" description="The client is notified, and reminded as the date approaches." actions={ask && <Button size="sm" onClick={() => setDialog("request")}><Plus className="h-4 w-4" /> Ask for a document</Button>} />
        <ul className="divide-y divide-line">{o.requests.map((r) => <li key={r.id} className="flex flex-wrap items-center justify-between gap-3 px-5 py-3">
          <div><p className="font-medium">{r.title} <Badge tone={r.status === "CLOSED" ? "success" : r.status === "SUBMITTED" ? "warning" : "neutral"}>{{ OPEN: "Waiting for client", SUBMITTED: "To check", CLOSED: "Accepted" }[r.status]}</Badge></p><p className="text-xs text-muted">{[r.documentType && labelOf(types.data, r.documentType), r.dueOn && `by ${formatDate(r.dueOn)}`, `${r.files} file(s)`, r.clientNote && `“${r.clientNote}”`].filter(Boolean).join(" · ")}</p></div>
          {ask && r.status === "SUBMITTED" && <div className="flex gap-2"><Link to={`/clients/${clientId}?tab=documents`}><Button size="sm" variant="ghost">See files</Button></Link><Button size="sm" variant="secondary" onClick={() => setDialog({ reject: r })}>Ask again</Button><Button size="sm" variant="success" onClick={() => attempt(() => review(r.id, { accept: true }), "Accepted")}>Accept</Button></div>}</li>)}
          {o.requests.length === 0 && <li className="px-5 py-6 text-sm text-muted">Nothing asked for.</li>}</ul>
      </Card>
      <Card>
        <CardHeader title="Returns shared" description="Share a return from its own page after approval." />
        <ul className="divide-y divide-line">{o.returns.map((r) => <li key={r.filingId} className="flex flex-wrap items-center justify-between gap-3 px-5 py-3"><div><Link to={`/returns/${r.filingId}`} className="font-medium text-emerald hover:underline">{typeLabel(r.type)}, {formatDate(r.periodStart)} – {formatDate(r.periodEnd)}</Link><p className="text-xs text-muted">Shared {formatDateTime(r.sharedAt)}{r.comment && ` · “${r.comment}”`}</p></div>
          <Badge tone={r.decision === "CONFIRMED" ? "success" : r.decision ? "danger" : "warning"}>{r.decision === "CONFIRMED" ? "Confirmed" : r.decision ? "Change asked" : "Waiting"}</Badge></li>)}
          {o.returns.length === 0 && <li className="px-5 py-6 text-sm text-muted">None.</li>}</ul>
      </Card>
      {dialog === "login" && <FormDialog title="Add client login" onClose={() => setDialog(null)} submitLabel="Create login" fields={[{ name: "fullName", label: "Name", required: true, max: 150 }, { name: "email", label: "Email", type: "email", required: true }, { name: "temporaryPassword", label: "Temporary password", type: "password", required: true, hint: HINT }]}
        onSubmit={async (v) => { store(await api.post<Overview>(`/client-access/${clientId}/logins`, v)); toast.success("Login created. Share the temporary password securely."); }} />}
      {dialog === "request" && <FormDialog title="Ask for a document" onClose={() => setDialog(null)} submitLabel="Ask" fields={[{ name: "title", label: "What do you need?", required: true, max: 200 }, { name: "documentType", label: "Type", type: "select", options: types.data ?? [] }, { name: "dueOn", label: "Needed by", type: "date" }, { name: "details", label: "Details", type: "textarea", max: 1000 }]}
        onSubmit={async (v) => { store(await api.post<Overview>(`/client-access/${clientId}/requests`, blankToNull(v))); toast.success("The client has been asked"); }} />}
      {dialog && typeof dialog === "object" && "reset" in dialog && <FormDialog title={`Reset password for ${dialog.reset.fullName}`} onClose={() => setDialog(null)} submitLabel="Reset" tone="danger" fields={[{ name: "temporaryPassword", label: "Temporary password", type: "password", required: true, hint: HINT }]}
        onSubmit={async (v) => store(await api.post<Overview>(`/client-access/${clientId}/logins/${dialog.reset.id}`, v))} />}
      {dialog && typeof dialog === "object" && "reject" in dialog && <ConfirmDialog open onOpenChange={(x) => !x && setDialog(null)} title="Ask again" description={dialog.reject.title} confirmLabel="Send" commentLabel="What is missing?" commentRequired onConfirm={(note) => review(dialog.reject.id, { accept: false, note })} />}
    </div>
  );
}
