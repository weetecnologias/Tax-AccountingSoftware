import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Sparkles } from "lucide-react";
import { useState } from "react";
import { Link } from "react-router-dom";
import { ClientSelect } from "@/components/client-select";
import { EmptyState, ErrorState, PageHeader, Skeleton } from "@/components/common";
import { attempt } from "@/components/form-dialog";
import { Button, Card, Field, Textarea } from "@/components/ui";
import { api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatDateTime } from "@/lib/utils";

export type Exchange = { id: string; clientId: string | null; clientName: string | null; purpose: string; question: string; contextSent: string; answer: string; model: string; askedAt: string };
export const useAssistant = () => useQuery({ queryKey: ["assistant"], queryFn: () => api.get<{ available: boolean; enabled: boolean }>("/assistant") });

export function AssistantPage() {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const status = useAssistant();
  const history = useQuery({ queryKey: ["assistant", "history"], queryFn: () => api.get<Exchange[]>("/assistant/history") });
  const [clientId, setClient] = useState<string | null>(null);
  const [question, setQuestion] = useState("");
  const [busy, setBusy] = useState(false);
  if (status.isError) return <ErrorState error={status.error} />;
  if (!status.data) return <Skeleton className="h-64" />;
  const on = status.data.available && status.data.enabled;
  const ask = async () => {
    setBusy(true);
    if (await attempt(() => api.post("/assistant/ask", { clientId: clientId || null, question }))) { setQuestion(""); await queryClient.invalidateQueries({ queryKey: ["assistant", "history"] }); }
    setBusy(false);
  };
  return (
    <div>
      <PageHeader title="Assistant" description="Suggests answers from your tax rules and a client's figures. It cannot change books or file returns; a person decides." />
      {!on ? <Card><EmptyState title="The assistant is switched off" description={status.data.available ? "An administrator can switch it on for your firm in Settings." : "The platform administrator has not set it up on this server."} action={status.data.available && can("SETTINGS_WRITE") && <Link to="/settings?tab=connections"><Button variant="secondary">Open settings</Button></Link>} /></Card> : (
        <Card className="space-y-4 p-5">
          <Field label="About a client (optional)" htmlFor="a-client" hint="Its totals and due dates are sent with names, PAN, GSTIN, email and phone removed."><ClientSelect id="a-client" value={clientId} allLabel="No client" onChange={setClient} /></Field>
          <Field label="Question" htmlFor="a-q"><Textarea id="a-q" rows={4} maxLength={4000} value={question} onChange={(e) => setQuestion(e.target.value)} placeholder="e.g. Which expenses rose the most, and what should I check before filing?" /></Field>
          <div className="flex justify-end"><Button loading={busy} disabled={!question.trim()} onClick={ask}><Sparkles className="h-4 w-4" /> Ask</Button></div>
        </Card>
      )}
      <div className="mt-5 space-y-4">{history.data?.map((x) => (
        <Card key={x.id} className="p-5">
          <p className="text-xs text-muted">{formatDateTime(x.askedAt)}{x.clientName && ` · ${x.clientName}`}{x.purpose === "NOTICE_REPLY" && " · Notice reply"}</p>
          <p className="mt-1 font-medium">{x.question}</p>
          <p className="mt-3 text-sm whitespace-pre-wrap">{x.answer}</p>
          <details className="mt-3 text-xs text-muted"><summary className="cursor-pointer">What was sent ({x.model})</summary><pre className="mt-2 max-h-60 overflow-auto rounded-md bg-page p-3 whitespace-pre-wrap">{x.contextSent}</pre></details>
        </Card>))}</div>
    </div>
  );
}
