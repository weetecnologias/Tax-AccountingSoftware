import { useQuery, useQueryClient } from "@tanstack/react-query";
import { CalendarPlus, Plus } from "lucide-react";
import { useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { toast } from "sonner";
import { ClientSelect } from "@/components/client-select";
import { EmptyState, ErrorState, LoadingRows, PageHeader } from "@/components/common";
import { FormDialog, attempt } from "@/components/form-dialog";
import { Badge, Button, Card, Field, Select, Table, Td, Th, type BadgeTone } from "@/components/ui";
import { useAssignableUsers } from "@/hooks/useReference";
import { api, qs } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { taxYearOf, todayIso, yearLabel } from "@/lib/periods";
import { formatDate, humanize } from "@/lib/utils";

type Item = {
  id: string; clientId: string | null; clientName: string | null; kind: "COMPLIANCE" | "TASK"; typeCode: string; title: string; description: string | null; gstin: string | null; periodStart: string | null; periodEnd: string | null;
  dueDate: string; dueDateProvisional: boolean; status: string; priority: string; assigneeId: string | null; assigneeName: string | null; completedOn: string | null; referenceNo: string | null; overdue: boolean; version: number;
};
type Summary = { overdue: number; dueToday: number; dueThisWeek: number; open: number; mine: number; doneThisMonth: number };
const TONES: Record<string, BadgeTone> = { PENDING: "neutral", IN_PROGRESS: "info", REVIEW: "warning", DONE: "success", NOT_APPLICABLE: "neutral" };
const STATUSES = Object.keys(TONES);

export function CompliancePage() {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const [params, setParams] = useSearchParams();
  const clientId = params.get("clientId"), mine = params.get("mine") === "1", kind = params.get("kind") ?? "", status = params.get("status") ?? "OPEN";
  const [dialog, setDialog] = useState<"task" | "generate" | Item | null>(null);
  const users = useAssignableUsers(undefined, can("WORK_WRITE"));
  const summary = useQuery({ queryKey: ["work", "summary"], queryFn: () => api.get<Summary>("/work/summary") });
  const items = useQuery({ queryKey: ["work", clientId, mine, kind, status], queryFn: () => api.get<Item[]>(`/work/items${qs({ clientId, mine: mine || undefined, kind, status: status === "OPEN" ? "" : status })}`) });
  const rows = items.data?.filter((i) => status !== "OPEN" || !["DONE", "NOT_APPLICABLE"].includes(i.status));
  const set = (k: string, v: string) => { const p = new URLSearchParams(params); if (v) p.set(k, v); else p.delete(k); setParams(p, { replace: true }); };
  const refresh = () => queryClient.invalidateQueries({ queryKey: ["work"] });
  const people = (users.data ?? []).map((u) => ({ value: u.id, label: u.fullName }));
  const s = summary.data;
  const year = taxYearOf(todayIso());

  return (
    <div>
      <PageHeader title="Compliance & tasks" description="Every filing and payment due date for every client, and your team's own tasks."
        actions={can("WORK_WRITE") && <>
          <Button variant="secondary" disabled={!clientId} title={clientId ? undefined : "Choose a client first"} onClick={() => setDialog("generate")}><CalendarPlus className="h-4 w-4" /> Client's calendar</Button>
          <Button onClick={() => setDialog("task")}><Plus className="h-4 w-4" /> New task</Button></>} />
      <div className="mb-5 grid grid-cols-2 gap-3 md:grid-cols-5">
        {([["Overdue", s?.overdue, "text-danger"], ["Due today", s?.dueToday, "text-[#8a5a12]"], ["Due in 7 days", s?.dueThisWeek, ""], ["Open", s?.open, ""], ["Done this month", s?.doneThisMonth, "text-emerald"]] as const).map(([l, n, c]) => (
          <Card key={l} className="p-4"><p className={`text-2xl font-semibold tabular-nums ${n ? c : ""}`}>{n ?? "–"}</p><p className="text-xs text-muted">{l}</p></Card>))}
      </div>
      <Card>
        <div className="flex flex-wrap items-end gap-3 border-b border-line p-4">
          <Field label="Client" htmlFor="w-client" className="min-w-72 flex-1"><ClientSelect id="w-client" value={clientId} allLabel="All clients" onChange={(v) => set("clientId", v)} /></Field>
          <Field label="Show" htmlFor="w-kind" className="w-40"><Select id="w-kind" value={kind} onChange={(e) => set("kind", e.target.value)}><option value="">Everything</option><option value="COMPLIANCE">Due dates</option><option value="TASK">Tasks</option></Select></Field>
          <Field label="Status" htmlFor="w-status" className="w-40"><Select id="w-status" value={status} onChange={(e) => set("status", e.target.value)}><option value="OPEN">Open</option>{STATUSES.map((x) => <option key={x} value={x}>{humanize(x)}</option>)}</Select></Field>
          <label className="flex items-center gap-2 pb-2 text-sm"><input type="checkbox" className="h-4 w-4 accent-emerald" checked={mine} onChange={(e) => set("mine", e.target.checked ? "1" : "")} /> Assigned to me</label>
        </div>
        {items.isError ? <ErrorState error={items.error} onRetry={() => items.refetch()} /> : (
          <Table>
            <thead><tr><Th>Due</Th><Th>Work</Th><Th>Client</Th><Th>Assigned to</Th><Th>Status</Th><Th /></tr></thead>
            <tbody>
              {items.isPending ? <LoadingRows cols={6} /> : rows!.map((i) => (
                <tr key={i.id}>
                  <Td className="whitespace-nowrap"><span className={i.overdue ? "font-medium text-danger" : ""}>{formatDate(i.dueDate)}</span>{i.overdue && <span className="block text-xs text-danger">Overdue</span>}{i.dueDateProvisional && <span className="block text-xs text-[#8a5a12]" title="The due-date rule has not been approved yet">Provisional</span>}</Td>
                  <Td><p className="font-medium">{i.title}{i.priority === "HIGH" && <Badge tone="danger" className="ml-1.5">High</Badge>}</p>{(i.gstin || i.description) && <p className="text-xs text-muted">{[i.gstin, i.description].filter(Boolean).join(" · ")}</p>}{i.referenceNo && <p className="text-xs text-muted">Ref. {i.referenceNo}</p>}</Td>
                  <Td>{i.clientId ? <Link to={`/tax?clientId=${i.clientId}`} className="hover:underline">{i.clientName}</Link> : <span className="text-muted">Internal</span>}</Td>
                  <Td className="text-muted">{i.assigneeName ?? "Nobody"}</Td>
                  <Td><Badge tone={TONES[i.status]}>{humanize(i.status)}</Badge></Td>
                  <Td className="text-right">{can("WORK_WRITE") && <Button size="sm" variant="ghost" onClick={() => setDialog(i)}>Update</Button>}</Td>
                </tr>
              ))}
            </tbody>
          </Table>
        )}
        {rows?.length === 0 && <EmptyState title="Nothing here" description={clientId ? "Use “Client's calendar” to add this client's due dates." : "Choose a client to create its calendar."} />}
      </Card>
      {dialog === "task" && (
        <FormDialog title="New task" onClose={() => setDialog(null)} initial={{ priority: "NORMAL" }} submitLabel="Add task" description={clientId ? "Linked to the client chosen on this page." : "Internal task. Choose a client on the page first to link it."}
          fields={[{ name: "title", label: "Task", required: true, max: 200, full: true }, { name: "dueDate", label: "Due", type: "date", required: true }, { name: "assigneeId", label: "Assign to", type: "select", options: people },
            { name: "priority", label: "Priority", type: "select", required: true, options: ["LOW", "NORMAL", "HIGH"].map((x) => ({ value: x, label: humanize(x) })) }, { name: "description", label: "Details", type: "textarea" }]}
          onSubmit={async (v) => { await api.post("/work/tasks", { clientId, title: v.title, description: v.description || null, dueDate: v.dueDate, priority: v.priority, assigneeId: v.assigneeId || null }); await refresh(); toast.success("Task added"); }} />
      )}
      {dialog === "generate" && clientId && <CalendarDialog clientId={clientId} years={[year - 1, year, year + 1]} onClose={() => setDialog(null)} onDone={refresh} />}
      {dialog && typeof dialog === "object" && (
        <FormDialog title={dialog.title} description={`Due ${formatDate(dialog.dueDate)}`} onClose={() => setDialog(null)}
          initial={{ status: dialog.status, assigneeId: dialog.assigneeId ?? "", priority: dialog.priority, dueDate: dialog.dueDate, completedOn: dialog.completedOn ?? todayIso(), referenceNo: dialog.referenceNo ?? "", description: dialog.description ?? "" }}
          fields={[{ name: "status", label: "Status", type: "select", required: true, options: STATUSES.map((x) => ({ value: x, label: humanize(x) })) }, { name: "assigneeId", label: "Assigned to", type: "select", options: people },
            { name: "priority", label: "Priority", type: "select", options: ["LOW", "NORMAL", "HIGH"].map((x) => ({ value: x, label: humanize(x) })) },
            { name: "dueDate", label: "Due", type: "date", required: true, when: () => dialog.kind === "TASK" },
            { name: "completedOn", label: "Done on", type: "date", when: (v) => v.status === "DONE" }, { name: "referenceNo", label: "Acknowledgement or challan number", max: 100, required: dialog.kind === "COMPLIANCE", when: (v) => v.status === "DONE" }, { name: "description", label: "Notes", type: "textarea" }]}
          onSubmit={async (v) => { await api.put(`/work/items/${dialog.id}`, { status: v.status, priority: v.priority || null, assigneeId: v.assigneeId || null, dueDate: v.dueDate || null, completedOn: v.completedOn || null, referenceNo: v.referenceNo || null, description: v.description || null, version: dialog.version }); await refresh(); toast.success("Updated"); }} />
      )}
    </div>
  );
}

type Profile = { businessIncome: boolean; taxAudit: boolean; tdsApplicable: boolean; tcsApplicable: boolean; advanceTax: boolean; previousTurnover: string | null };
/** What applies to the client decides which due dates it gets. */
function CalendarDialog({ clientId, years, onClose, onDone }: { clientId: string; years: number[]; onClose: () => void; onDone: () => unknown }) {
  const profile = useQuery({ queryKey: ["tax-profile", clientId], queryFn: () => api.get<Profile>(`/work/tax-profiles/${clientId}`), staleTime: 0, gcTime: 0 });
  if (!profile.data) return null;
  const p = profile.data;
  return (
    <FormDialog title="Client's calendar" description="Tick what applies. GST due dates follow the client's active registrations. Existing entries are kept." submitLabel="Create due dates" onClose={onClose}
      initial={{ year: String(years[1]), businessIncome: String(p.businessIncome), taxAudit: String(p.taxAudit), tdsApplicable: String(p.tdsApplicable), tcsApplicable: String(p.tcsApplicable), advanceTax: String(p.advanceTax), previousTurnover: p.previousTurnover ?? "" }}
      fields={[{ name: "year", label: "Financial year", type: "select", required: true, options: years.map((y) => ({ value: String(y), label: yearLabel(y) })) }, { name: "previousTurnover", label: "Last year's turnover (₹)", type: "amount" },
        { name: "businessIncome", label: "Has business income", type: "checkbox" }, { name: "taxAudit", label: "Tax audit applies", type: "checkbox" }, { name: "tdsApplicable", label: "Deducts TDS", type: "checkbox" },
        { name: "tcsApplicable", label: "Collects TCS", type: "checkbox" }, { name: "advanceTax", label: "Pays advance tax", type: "checkbox" }]}
      onSubmit={async (v) => {
        const yes = (k: string) => v[k] === "true";
        await api.put(`/work/tax-profiles/${clientId}`, { businessIncome: yes("businessIncome"), taxAudit: yes("taxAudit"), tdsApplicable: yes("tdsApplicable"), tcsApplicable: yes("tcsApplicable"), advanceTax: yes("advanceTax"), previousTurnover: v.previousTurnover || null });
        const r = await api.post<Record<string, number>>("/work/generate", { clientId, financialYear: yearLabel(Number(v.year)) });
        void attempt(async () => { await onDone(); });
        toast.success(`${Object.values(r)[0]} due dates added`);
      }} />
  );
}
