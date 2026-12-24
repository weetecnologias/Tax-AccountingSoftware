import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowLeft, Sparkles } from "lucide-react";
import { useState } from "react";
import { Link, useParams } from "react-router-dom";
import { toast } from "sonner";
import { ConfirmDialog, DetailList, ErrorState, PageHeader, Skeleton, StatusBadge } from "@/components/common";
import { FormDialog, attempt } from "@/components/form-dialog";
import { Button, Card, CardHeader, Textarea } from "@/components/ui";
import { api } from "@/lib/api";
import { formatINR } from "@/lib/money";
import { todayIso } from "@/lib/periods";
import { formatDate } from "@/lib/utils";
import { useAssistant, type Exchange } from "../assistant/AssistantPage";
import { noticeTitle, type Notice } from "./NoticesTab";

export function NoticePage() {
  const { id = "" } = useParams();
  const queryClient = useQueryClient();
  const q = useQuery({ queryKey: ["notice", id], queryFn: () => api.get<Notice>(`/notices/${id}`) });
  const assistant = useAssistant();
  const [text, setText] = useState<string | null>(null);
  const [dialog, setDialog] = useState<"approve" | "redraft" | "close" | "replied" | "suggest" | null>(null);
  const [busy, setBusy] = useState(false);
  if (q.isError) return <ErrorState error={q.error} onRetry={() => q.refetch()} />;
  if (q.isPending) return <Skeleton className="h-96" />;
  const n = q.data, has = (a: string) => n.allowedActions.includes(a), draft = text ?? n.reply ?? "";
  const store = (x: Notice) => { queryClient.setQueryData(["notice", id], x); setText(null); for (const k of ["notices", "work"]) void queryClient.invalidateQueries({ queryKey: [k] }); };
  return (
    <div>
      <PageHeader title={noticeTitle(n)} description={`${n.clientName} · ${n.noticeType}`} actions={<Link to={`/tax?clientId=${n.clientId}&tab=notices`}><Button variant="secondary"><ArrowLeft className="h-4 w-4" /> Notices</Button></Link>} />
      <Card className="mb-5 flex flex-wrap items-center justify-between gap-3 px-5 py-4"><StatusBadge status={n.status} />
        <div className="flex flex-wrap gap-2">
          {has("REDRAFT") && <Button size="sm" variant="secondary" onClick={() => setDialog("redraft")}>Change the reply</Button>}
          {has("APPROVE") && <Button size="sm" variant="success" onClick={() => setDialog("approve")}>Approve reply</Button>}
          {has("RECORD_REPLY") && <Button size="sm" onClick={() => setDialog("replied")}>Record that it was sent</Button>}
          {has("CLOSE") && <Button size="sm" onClick={() => setDialog("close")}>Close notice</Button>}
        </div></Card>
      <Card className="mb-5 p-5"><DetailList items={[{ label: "Subject", value: n.subject }, { label: "Period", value: n.periodLabel }, { label: "Demand", value: n.demand ? `₹${formatINR(n.demand)}` : "None stated" }, { label: "Issued", value: formatDate(n.issuedOn) }, { label: "Reply due", value: formatDate(n.replyDue) }, { label: "Reply sent", value: n.repliedOn ? `${formatDate(n.repliedOn)} · ${n.replyReference}` : "Not yet" }, { label: "Reply drafted by", value: n.replyBy }, { label: "Reply approved by", value: n.approvedBy }]} /></Card>
      <Card>
        <CardHeader title="Reply" actions={has("DRAFT") && assistant.data?.enabled && assistant.data.available && <Button size="sm" variant="secondary" onClick={() => setDialog("suggest")}><Sparkles className="h-4 w-4" /> Suggest a draft</Button>} />
        <div className="p-5">{has("DRAFT") ? <>
          <Textarea aria-label="Reply" rows={16} maxLength={20000} value={draft} onChange={(e) => setText(e.target.value)} />
          <div className="mt-3 flex justify-end"><Button disabled={!draft.trim() || draft === n.reply} loading={busy} onClick={async () => { setBusy(true); await attempt(async () => store(await api.post<Notice>(`/notices/${id}/reply`, { reply: draft })), "Reply saved and sent for approval"); setBusy(false); }}>Save and ask for approval</Button></div></>
          : <p className="text-sm whitespace-pre-wrap">{n.reply ?? "No reply drafted."}</p>}</div>
      </Card>
      {dialog === "suggest" && <FormDialog title="Suggest a draft" description="The notice details and this client's figures go to the assistant with names and tax numbers removed. Check every statement before using the draft." submitLabel="Write draft" onClose={() => setDialog(null)} fields={[{ name: "question", label: "Points the reply should make", type: "textarea", required: true, max: 4000 }]}
        onSubmit={async (v) => { const x = await api.post<Exchange>("/assistant/ask", { noticeId: id, question: v.question }); setText(x.answer); toast.success("Draft added below. It is not saved yet."); }} />}
      {dialog === "replied" && <FormDialog title="Record that the reply was sent" description="Send it on the official portal first." submitLabel="Record" onClose={() => setDialog(null)} initial={{ filedOn: todayIso() }} fields={[{ name: "filedOn", label: "Sent on", type: "date", required: true }, { name: "referenceNo", label: "Acknowledgement number", required: true, max: 100 }]} onSubmit={async (v) => store(await api.post<Notice>(`/notices/${id}/replied`, v))} />}
      {(dialog === "approve" || dialog === "redraft" || dialog === "close") && <ConfirmDialog open onOpenChange={(o) => !o && setDialog(null)} title={{ approve: "Approve reply", redraft: "Change the reply", close: "Close notice" }[dialog]} description={{ approve: "The reply can then be sent on the official portal.", redraft: "The approval is withdrawn and the reply can be edited.", close: "The department accepted the reply or the matter is settled." }[dialog]} confirmLabel={{ approve: "Approve", redraft: "Withdraw approval", close: "Close" }[dialog]} tone={dialog === "approve" ? "success" : "primary"}
        onConfirm={async () => store(await api.post<Notice>(`/notices/${id}/${dialog}`))} />}
    </div>
  );
}
