import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowLeft, Check, ListPlus, Play, X } from "lucide-react";
import { useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { ClientSelect } from "@/components/client-select";
import { EmptyState, ErrorState, PageHeader, Skeleton } from "@/components/common";
import { attempt, FormDialog } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Field, Input, Select, Table, Td, Textarea, Th, type BadgeTone } from "@/components/ui";
import { api, qs } from "@/lib/api";
import { useAssignableUsers } from "@/hooks/useReference";
import { useAuth } from "@/lib/auth";
import { formatINR } from "@/lib/money";
import { formatDate, formatDateTime } from "@/lib/utils";

type Status = { aiAvailable: boolean; aiEnabled: boolean; aiRunsLeftToday: number };
type Overview = { clientId: string; clientName: string; runId: string | null; status: string | null; checkedAt: string | null; urgent: number; medium: number; low: number };
type RunSummary = { id: string; createdAt: string; createdBy: string; status: string; useAi: boolean; open: number; urgent: number };
type Finding = {
  id: string; ref: string; specialist: string; severity: "HIGH" | "MEDIUM" | "LOW"; title: string; detail: string; evidence: { what: string; date: string | null; amount: string | null }[]; affects: Record<string, string>;
  link: string | null; decision: "OPEN" | "TASK" | "DISMISSED"; decisionNote: string | null; decidedBy: string | null; workItemId: string | null; mayDismiss: boolean;
};
type Body = {
  problem?: string; summary?: string; questions?: string[]; opinions?: { ref: string; priority: string; reason: string; nextStep: string }[]; replies?: { ref: string; to: string; stance: string; text: string }[]; unsupported?: string[];
};
type Message = { round: number; author: string; ok: boolean; body: Body; sent: string; model: string | null };
type Run = {
  id: string; clientId: string; clientName: string; question: string | null; from: string; to: string; status: string; useAi: boolean; step: string | null; checked: { specialist: string; name: string; result: string; note: string | null }[];
  conclusion: { order: string[]; byAi: boolean; text: string; disagreements: { ref: string; text: string }[]; askPerson: string[]; unsupported: string[] } | null;
  error: string | null; createdBy: string; createdAt: string; finishedAt: string | null; inputTokens: number; outputTokens: number; findings: Finding[]; messages: Message[];
};

const NAMES: Record<string, string> = { ACCOUNTING: "Accounting", GST: "GST", INCOME_TAX: "Income tax & TDS", AUDIT: "Audit & compliance", COORDINATOR: "Coordinator" };
const TEAM = ["ACCOUNTING", "GST", "INCOME_TAX", "AUDIT"];
const SEVERITY: Record<string, { label: string; tone: BadgeTone }> = { HIGH: { label: "Urgent", tone: "danger" }, MEDIUM: { label: "Soon", tone: "warning" }, LOW: { label: "When convenient", tone: "neutral" } };
const running = (s: string | null | undefined) => s === "QUEUED" || s === "RUNNING";
const today = () => new Intl.DateTimeFormat("en-CA", { timeZone: "Asia/Kolkata" }).format(new Date());

export function TeamPage() {
  const [params, setParams] = useSearchParams();
  const clientId = params.get("clientId");
  const status = useQuery({ queryKey: ["team", "status"], queryFn: () => api.get<Status>("/team/status") });
  if (status.isError) return <ErrorState error={status.error} />;
  if (!status.data) return <Skeleton className="h-64" />;
  return (
    <div>
      <PageHeader title="AI Team" description="Four specialists check a client's records, tell each other what they found, and a coordinator sums up. They only read; you decide what to do." />
      {clientId ? <ClientTeam key={clientId} clientId={clientId} status={status.data} onBack={() => setParams({})} /> : <AllClients onOpen={(id) => setParams({ clientId: id })} />}
    </div>
  );
}

function AllClients({ onOpen }: { onOpen: (id: string) => void }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const list = useQuery({ queryKey: ["team", "overview"], queryFn: () => api.get<Overview[]>("/team/overview"), refetchInterval: (q) => (q.state.data?.some((c) => running(c.status)) ? 2000 : false) });
  if (list.isError) return <ErrorState error={list.error} onRetry={() => list.refetch()} />;
  if (!list.data) return <Skeleton className="h-64" />;
  return (
    <Card>
      <CardHeader title="All clients" description="Open findings from each client's latest review" actions={can("WORK_WRITE") && list.data.length > 0 &&
        <Button disabled={list.data.some((c) => running(c.status))} onClick={() => attempt(async () => { await api.post("/team/runs/all"); await queryClient.invalidateQueries({ queryKey: ["team"] }); }, "The team started on every client")}><Play className="h-4 w-4" /> Check every client</Button>} />
      {list.data.length === 0 ? <EmptyState title="No active clients" description="The team can check a client once the client is active." /> : (
        <Table>
          <thead><tr><Th>Client</Th><Th className="text-right">Urgent</Th><Th className="text-right">Soon</Th><Th className="text-right">When convenient</Th><Th>Last review</Th></tr></thead>
          <tbody>{list.data.map((c) => (
            <tr key={c.clientId}>
              <Td><button className="cursor-pointer text-left font-medium text-emerald hover:underline" onClick={() => onOpen(c.clientId)}>{c.clientName}</button></Td>
              <Td className="text-right">{c.checkedAt ? c.urgent > 0 ? <Badge tone="danger">{c.urgent}</Badge> : 0 : "–"}</Td><Td className="text-right">{c.checkedAt ? c.medium : "–"}</Td><Td className="text-right">{c.checkedAt ? c.low : "–"}</Td>
              <Td>{running(c.status) ? "Checking now…" : c.status === "FAILED" ? <Badge tone="danger">Stopped</Badge> : c.checkedAt ? formatDateTime(c.checkedAt) : <span className="text-muted">Not checked yet</span>}</Td>
            </tr>))}</tbody>
        </Table>
      )}
    </Card>
  );
}

function ClientTeam({ clientId, status, onBack }: { clientId: string; status: Status; onBack: () => void }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const [, setParams] = useSearchParams();
  const [picked, setPicked] = useState<string | null>(null);
  const aiOn = status.aiAvailable && status.aiEnabled;
  const [useAi, setUseAi] = useState(aiOn);
  const [asOf, setAsOf] = useState(today);
  const [question, setQuestion] = useState("");
  const [busy, setBusy] = useState(false);
  const runs = useQuery({ queryKey: ["team", "runs", clientId], queryFn: () => api.get<RunSummary[]>(`/team/runs${qs({ clientId })}`) });
  const id = picked ?? runs.data?.[0]?.id;
  const run = useQuery({ queryKey: ["team", "run", id], queryFn: () => api.get<Run>(`/team/runs/${id}`), enabled: !!id, refetchInterval: (q) => (running(q.state.data?.status) ? 1500 : false) });
  if (runs.isError) return <ErrorState error={runs.error} />;
  const start = async () => {
    setBusy(true);
    await attempt(async () => {
      const r = await api.post<Run>("/team/runs", { clientId, useAi, asOf, question: useAi && question.trim() ? question.trim() : null });
      queryClient.setQueryData(["team", "run", r.id], r);
      setPicked(r.id);
      setQuestion("");
      await queryClient.invalidateQueries({ queryKey: ["team", "runs", clientId] });
    });
    setBusy(false);
  };
  return (
    <div className="space-y-5">
      <Card className="space-y-4 p-5">
        <div className="flex flex-wrap items-end gap-3">
          <Button variant="ghost" onClick={onBack}><ArrowLeft className="h-4 w-4" /> All clients</Button>
          <Field label="Client" htmlFor="t-client" className="min-w-64 flex-1"><ClientSelect id="t-client" value={clientId} onChange={(v) => setParams(v ? { clientId: v } : {})} /></Field>
          <Field label="Check records up to" htmlFor="t-date"><Input id="t-date" type="date" max={today()} value={asOf} onChange={(e) => setAsOf(e.target.value)} /></Field>
          {(runs.data?.length ?? 0) > 1 && <Field label="Review" htmlFor="t-run"><Select id="t-run" value={id} onChange={(e) => setPicked(e.target.value)}>{runs.data!.map((r) => <option key={r.id} value={r.id}>{formatDateTime(r.createdAt)}</option>)}</Select></Field>}
          {can("WORK_WRITE") && <Button loading={busy} disabled={!asOf || running(run.data?.status)} onClick={start}><Play className="h-4 w-4" /> Start the team</Button>}
        </div>
        {aiOn ? (
          <>
            <label className="flex items-start gap-2 text-sm"><input type="checkbox" className="mt-0.5 h-4 w-4 accent-emerald" checked={useAi} onChange={(e) => setUseAi(e.target.checked)} />
              <span>Let the AI discuss the findings. Findings and totals go to Anthropic's Claude without names, PAN or GSTIN. {status.aiRunsLeftToday} of these reviews left today.</span></label>
            {useAi && <Field label="Question for the team (optional)" htmlFor="t-q"><Textarea id="t-q" rows={2} maxLength={1000} value={question} onChange={(e) => setQuestion(e.target.value)} placeholder="e.g. Can we file this month's return?" /></Field>}
          </>
        ) : <p className="text-sm text-muted">The AI discussion is off{status.aiAvailable ? ". An administrator can switch it on in Settings." : ", because no AI key is set up on this server."} The specialists still run their fixed checks and pass findings to each other.</p>}
      </Card>
      {id ? run.isError ? <ErrorState error={run.error} /> : run.data ? <Review run={run.data} /> : <Skeleton className="h-64" />
        : runs.data && <Card><EmptyState title="Not checked yet" description="Start the team to check this client's books, GST, income tax and compliance." /></Card>}
    </div>
  );
}

function Review({ run }: { run: Run }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const [dialog, setDialog] = useState<{ kind: "task" | "dismiss"; finding: Finding } | null>(null);
  const people = useAssignableUsers("WORK_WRITE", dialog?.kind === "task");
  if (running(run.status)) return <Card className="p-6" role="status"><p className="font-medium">{run.step ?? "Waiting to start"}…</p><p className="mt-1 text-sm text-muted">You can leave this page. You will get a notification when the team is done.</p></Card>;
  if (run.status === "FAILED") return <Card className="p-6" role="alert"><p className="font-medium text-danger">The review stopped</p><p className="mt-1 text-sm">{run.error}</p></Card>;
  const c = run.conclusion;
  const byRef = new Map(run.findings.map((f) => [f.ref, f]));
  const ordered = (c?.order ?? []).flatMap((r) => byRef.get(r) ?? []);
  const saved = (r: Run) => { queryClient.setQueryData(["team", "run", run.id], r); void queryClient.invalidateQueries({ queryKey: ["team", "overview"] }); };
  const said = (round: number, who: string) => run.messages.find((m) => m.round === round && m.author === who);
  return (
    <>
      <Card className="p-5">
        <div className="flex flex-wrap items-center gap-2"><h2 className="font-semibold">Coordinator's conclusion</h2><Badge tone={c?.byAi ? "info" : "neutral"}>{c?.byAi ? "Written by AI" : "From fixed checks"}</Badge>{run.status === "PARTIAL" && <Badge tone="warning">Some AI answers are missing</Badge>}</div>
        <p className="mt-1 text-xs text-muted">{formatDate(run.from)} to {formatDate(run.to)} · started by {run.createdBy}, {formatDateTime(run.createdAt)}</p>
        {run.question && <p className="mt-3 text-sm"><span className="font-medium">Question:</span> {run.question}</p>}
        <p className="mt-3 text-sm whitespace-pre-wrap">{c?.text}</p>
        {!!c?.disagreements.length && <div className="mt-4"><h3 className="text-sm font-medium">Where they disagree</h3><ul className="mt-1 list-disc space-y-1 pl-5 text-sm">{c.disagreements.map((d, i) => <li key={i}>{d.ref}: {d.text}</li>)}</ul></div>}
        {!!c?.askPerson.length && <div className="mt-4"><h3 className="text-sm font-medium">For you to decide</h3><ul className="mt-1 list-disc space-y-1 pl-5 text-sm">{c.askPerson.map((d, i) => <li key={i}>{d}</li>)}</ul></div>}
        <Unsupported list={c?.unsupported} />
      </Card>

      <div className="grid gap-4 md:grid-cols-2">{TEAM.map((s) => {
        const mine = run.findings.filter((f) => f.specialist === s), checks = run.checked.filter((x) => x.specialist === s), skipped = checks.filter((x) => x.result === "NOT_CHECKED"), opinion = said(1, s), reply = said(2, s);
        const heard = run.findings.filter((f) => f.affects[s]);
        return (
          <Card key={s} className="p-5" role="region" aria-label={`${NAMES[s]} specialist`}>
            <div className="flex items-center justify-between gap-2"><h3 className="font-semibold">{NAMES[s]}</h3><span className="text-xs text-muted">{checks.filter((x) => x.result === "OK" || x.result === "FOUND").length} checks run, {mine.length} found something</span></div>
            {opinion && (opinion.ok ? <div className="mt-3 text-sm"><p>{opinion.body.summary}</p><Unsupported list={opinion.body.unsupported} /></div> : <p className="mt-3 text-sm text-[#8a5a12]">No AI opinion: {opinion.body.problem}</p>)}
            {heard.length > 0 && <div className="mt-3 text-sm"><p className="font-medium">Heard from the others</p><ul className="mt-1 space-y-1">{heard.map((f) => <li key={f.ref}><span className="text-muted">{NAMES[f.specialist]}, {f.ref}:</span> {f.affects[s]}</li>)}</ul></div>}
            {reply?.ok && !!reply.body.replies?.length && <div className="mt-3 text-sm"><p className="font-medium">Reply to the others</p><ul className="mt-1 space-y-1">{reply.body.replies.map((r, i) => <li key={i}><span className="text-muted">To {NAMES[r.to]}, {r.ref}{r.stance === "DISAGREE" && " (disagrees)"}:</span> {r.text}</li>)}</ul></div>}
            {!!opinion?.body.questions?.length && <div className="mt-3 text-sm"><p className="font-medium">Questions for the client</p><ul className="mt-1 list-disc space-y-1 pl-5">{opinion.body.questions.map((q, i) => <li key={i}>{q}</li>)}</ul></div>}
            <details className="mt-3 text-sm"><summary className="cursor-pointer text-muted">What was checked{skipped.length > 0 && ` (${skipped.length} not possible)`}</summary>
              <ul className="mt-2 space-y-1">{checks.map((x) => <li key={x.name} className="flex items-start gap-2">{x.result === "OK" ? <Check className="mt-0.5 h-4 w-4 shrink-0 text-emerald" aria-hidden /> : <X className="mt-0.5 h-4 w-4 shrink-0 text-muted" aria-hidden />}
                <span>{x.name}: {({ OK: "nothing wrong", FOUND: "see findings", NOT_APPLICABLE: "does not apply", NOT_CHECKED: "not checked" } as Record<string, string>)[x.result]}{x.note && `. ${x.note}`}</span></li>)}</ul></details>
          </Card>);
      })}</div>

      <Card>
        <CardHeader title={`Findings (${ordered.length})`} description="In the order to handle them. Every figure comes from the books." />
        {ordered.length === 0 ? <EmptyState title="Nothing to correct" description="The checks found no problem. See each specialist for what was checked." /> : <ul className="divide-y divide-line">{ordered.map((f) => {
          const view = said(1, f.specialist)?.body.opinions?.find((o) => o.ref === f.ref);
          return (
            <li key={f.id} className="p-5">
              <div className="flex flex-wrap items-start justify-between gap-3">
                <div className="min-w-0 flex-1">
                  <p className="flex flex-wrap items-center gap-2"><Badge tone={SEVERITY[f.severity].tone}>{SEVERITY[f.severity].label}</Badge><span className="font-medium">{f.title}</span><span className="text-xs text-muted">{f.ref} · {NAMES[f.specialist]}</span></p>
                  <p className="mt-1.5 text-sm">{f.detail}</p>
                  {view && <p className="mt-1.5 text-sm"><span className="font-medium">AI view:</span> {view.reason} {view.nextStep}</p>}
                  {f.evidence.length > 0 && <details className="mt-2 text-sm"><summary className="cursor-pointer text-muted">Show the records</summary><table className="mt-2 w-full"><tbody>{f.evidence.map((e, i) => <tr key={i} className="border-t border-line"><td className="py-1 pr-3">{e.what}</td><td className="py-1 pr-3 whitespace-nowrap">{formatDate(e.date)}</td><td className="py-1 text-right whitespace-nowrap">{e.amount && formatINR(e.amount)}</td></tr>)}</tbody></table>
                    {f.evidence.length === 12 && <p className="mt-1 text-xs text-muted">Only the first 12 are shown.</p>}</details>}
                </div>
                <div className="flex shrink-0 flex-wrap items-center gap-2">
                  {f.link && <Link to={f.link}><Button size="sm" variant="secondary">Open records</Button></Link>}
                  {f.decision === "OPEN" && can("WORK_WRITE") && <Button size="sm" variant="secondary" onClick={() => setDialog({ kind: "task", finding: f })}><ListPlus className="h-4 w-4" /> Make a task</Button>}
                  {f.decision === "OPEN" && f.mayDismiss && <Button size="sm" variant="ghost" onClick={() => setDialog({ kind: "dismiss", finding: f })}>Dismiss</Button>}
                  {f.decision !== "OPEN" && <Badge tone={f.decision === "TASK" ? "success" : "neutral"}>{f.decision === "TASK" ? "Task made" : "Dismissed"} by {f.decidedBy}</Badge>}
                </div>
              </div>
              {f.decisionNote && <p className="mt-2 text-sm text-muted">Reason: {f.decisionNote}</p>}
            </li>);
        })}</ul>}
      </Card>
      {run.messages.length > 0 && <details className="text-xs text-muted"><summary className="cursor-pointer">What was sent to the AI ({run.messages.find((m) => m.model)?.model ?? "no answer"}, {(run.inputTokens + run.outputTokens).toLocaleString("en-IN")} tokens)</summary><pre className="mt-2 max-h-80 overflow-auto rounded-md bg-page p-3 whitespace-pre-wrap">{run.messages.map((m) => `--- ${NAMES[m.author]}, round ${m.round}\n${m.sent}`).join("\n\n")}</pre></details>}

      {dialog?.kind === "task" && <FormDialog title="Make a task" description={dialog.finding.title} submitLabel="Make the task" onClose={() => setDialog(null)} fields={[{ name: "dueDate", label: "Due", type: "date", required: true }, { name: "assigneeId", label: "Assign to", type: "select", options: (people.data ?? []).map((u) => ({ value: u.id, label: u.fullName })) }]}
        onSubmit={async (v) => saved(await api.post<Run>(`/team/findings/${dialog.finding.id}/task`, { dueDate: v.dueDate, assigneeId: v.assigneeId || null }))} />}
      {dialog?.kind === "dismiss" && <FormDialog title="Dismiss this finding" description="It stays dismissed until the figures behind it change." submitLabel="Dismiss finding" onClose={() => setDialog(null)} fields={[{ name: "reason", label: "Reason", type: "textarea", required: true, max: 500 }]}
        onSubmit={async (v) => saved(await api.post<Run>(`/team/findings/${dialog.finding.id}/dismiss`, { reason: v.reason }))} />}
    </>
  );
}

function Unsupported({ list }: { list?: string[] }) {
  return list?.length ? <p role="note" className="mt-2 text-sm text-[#8a5a12]">Check before relying on this: {list.join(", ")} {list.length === 1 ? "is" : "are"} not in the records the AI was given.</p> : null;
}
