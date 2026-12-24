import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowLeft, Check, GitBranchPlus, X } from "lucide-react";
import { useState } from "react";
import { Link, useParams } from "react-router-dom";
import { toast } from "sonner";
import { ConfirmDialog, DetailList, ErrorState, PageHeader, Skeleton, StatusBadge } from "@/components/common";
import { attempt } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Field, Input, Table, Td, Textarea, Th } from "@/components/ui";
import { ApiError, api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatDate, formatDateTime } from "@/lib/utils";
import { JsonEditor, type Json } from "./json-editor";
import { CATEGORIES } from "./TaxRulesPage";

type Version = {
  id: string; versionNo: number; effectiveFrom: string; effectiveTo: string | null; appliesTo: string; legalReference: string; officialSource: string; changeNote: string | null;
  parameters: Json; testCases: Json; status: string; draftedBy: string | null; draftedAt: string; reviewedBy: string | null; reviewedAt: string | null; reviewComment: string | null;
  testResults: { number: number; input: string; expected: string; actual: string; passed: boolean }[];
};
type Rule = { id: string; code: string; name: string; category: string; kind: string; versions: Version[] };
type Impact = {
  firms: { firm: string; clients: number; drafts: number; finalised: number; openDueDates: number }[];
  ownItems: { clientId: string; client: string; type: string; entityId: string; label: string; appliesOn: string; finalised: boolean }[];
};
type Draft = Pick<Version, "effectiveFrom" | "appliesTo" | "legalReference" | "officialSource" | "parameters" | "testCases"> & { effectiveTo: string; changeNote: string };

export function TaxRulePage() {
  const { id = "" } = useParams();
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const rule = useQuery({ queryKey: ["tax-rule", id], queryFn: () => api.get<Rule>(`/tax-rules/${id}`) });
  const [selected, setSelected] = useState<string | null>(null);
  const [editing, setEditing] = useState<{ version: Version | null; draft: Draft } | null>(null);
  const [action, setAction] = useState<"submit" | "approve" | "reject" | "delete" | null>(null);
  if (rule.isError) return <ErrorState error={rule.error} onRetry={() => rule.refetch()} />;
  if (rule.isPending) return <Skeleton className="h-96" />;
  const r = rule.data;
  const versions = [...r.versions].sort((a, b) => b.versionNo - a.versionNo);
  const v = versions.find((x) => x.id === selected) ?? versions[0];
  const store = (next: Rule) => { queryClient.setQueryData(["tax-rule", id], next); void queryClient.invalidateQueries({ queryKey: ["tax-rules"] }); void queryClient.invalidateQueries({ queryKey: ["gst-rates"] }); };
  const open = (from: Version, version: Version | null) => setEditing({ version, draft: { effectiveFrom: version ? from.effectiveFrom : "", effectiveTo: version?.effectiveTo ?? "", appliesTo: from.appliesTo, legalReference: version ? from.legalReference : "",
    officialSource: version ? from.officialSource : "", changeNote: version?.changeNote ?? "", parameters: from.parameters, testCases: from.testCases } });
  const failing = v.testResults.filter((t) => !t.passed).length;

  return (
    <div>
      <PageHeader title={r.name} description={`${r.code} · ${CATEGORIES[r.category] ?? r.category}`}
        actions={<>
          <Link to="/tax-rules"><Button variant="secondary"><ArrowLeft className="h-4 w-4" /> Tax rules</Button></Link>
          {can("TAX_RULES_WRITE") && !editing && <Button onClick={() => open(versions[0], null)}><GitBranchPlus className="h-4 w-4" /> Change this rule</Button>}
        </>} />
      <div className="grid gap-5 lg:grid-cols-[16rem_1fr]">
        <Card className="self-start">
          <p className="border-b border-line px-4 py-3 text-sm font-semibold">Versions</p>
          <ul>
            {versions.map((x) => (
              <li key={x.id}>
                <button type="button" aria-current={x.id === v.id} onClick={() => { setSelected(x.id); setEditing(null); }} className={`w-full cursor-pointer border-b border-line px-4 py-3 text-left text-sm hover:bg-mint/40 ${x.id === v.id ? "bg-mint/60" : ""}`}>
                  <span className="flex items-center justify-between gap-2 font-medium">Version {x.versionNo}<StatusBadge status={x.status} /></span>
                  <span className="mt-1 block text-xs text-muted">{formatDate(x.effectiveFrom)} → {x.effectiveTo ? formatDate(x.effectiveTo) : "now"}</span>
                </button>
              </li>
            ))}
          </ul>
        </Card>
        {editing ? <Editor rule={r} version={editing.version} initial={editing.draft} onClose={() => setEditing(null)} onSaved={(next, versionId) => { store(next); setSelected(versionId); setEditing(null); }} /> : (
          <div className="min-w-0 space-y-5">
            <Card>
              <CardHeader title={`Version ${v.versionNo}`} actions={<div className="flex flex-wrap gap-2">
                {v.status === "DRAFT" && can("TAX_RULES_WRITE") && <>
                  <Button size="sm" variant="secondary" className="text-danger" onClick={() => setAction("delete")}>Delete draft</Button>
                  <Button size="sm" variant="secondary" onClick={() => open(v, v)}>Edit</Button>
                  <Button size="sm" onClick={() => setAction("submit")}>Send for approval</Button></>}
                {v.status === "IN_REVIEW" && can("TAX_RULES_APPROVE") && <>
                  <Button size="sm" variant="secondary" className="text-danger" onClick={() => setAction("reject")}>Reject</Button>
                  <Button size="sm" variant="success" onClick={() => setAction("approve")}>Approve</Button></>}
              </div>} />
              <div className="p-5">
                <DetailList items={[
                  { label: "Effective", value: `${formatDate(v.effectiveFrom)} → ${v.effectiveTo ? formatDate(v.effectiveTo) : "until changed"}` }, { label: "Applies to", value: v.appliesTo }, { label: "Legal reference", value: v.legalReference },
                  { label: "Official source", value: v.officialSource }, { label: "Drafted by", value: `${v.draftedBy ?? "Starting rulebook"} · ${formatDateTime(v.draftedAt)}` },
                  { label: "Reviewed by", value: v.reviewedBy ? `${v.reviewedBy} · ${formatDateTime(v.reviewedAt)}` : "Not reviewed" },
                ]} />
                {v.changeNote && <p className="mt-4 rounded-md bg-page p-3 text-sm">{v.changeNote}</p>}
                {v.reviewComment && <p className="mt-3 text-sm text-muted">Review comment: “{v.reviewComment}”</p>}
              </div>
            </Card>
            <Card><CardHeader title="Values" /><div className="p-5"><JsonEditor readOnly value={v.parameters} onChange={() => {}} /></div></Card>
            <Card>
              <CardHeader title="Test cases" description="Worked examples run on every view. All must pass before approval." actions={<Badge tone={failing || !v.testResults.length ? "danger" : "success"}>{!v.testResults.length ? "No tests" : failing ? `${failing} failing` : "All pass"}</Badge>} />
              <Table>
                <thead><tr><Th>#</Th><Th>Input</Th><Th className="text-right">Expected</Th><Th className="text-right">Calculated</Th><Th /></tr></thead>
                <tbody>{v.testResults.map((t) => (
                  <tr key={t.number}><Td>{t.number}</Td><Td className="font-mono text-xs">{t.input.replace(/[{}"]/g, "").replace(/,/g, ", ")}</Td><Td className="text-right font-mono">{t.expected}</Td><Td className="text-right font-mono">{t.actual}</Td>
                    <Td>{t.passed ? <Check className="h-4 w-4 text-emerald" aria-label="Passed" /> : <X className="h-4 w-4 text-danger" aria-label="Failed" />}</Td></tr>))}</tbody>
              </Table>
            </Card>
            <ImpactCard versionId={v.id} />
          </div>
        )}
      </div>
      {action && (
        <ConfirmDialog open onOpenChange={(o) => !o && setAction(null)}
          title={{ submit: "Send for approval", approve: "Approve version", reject: "Reject version", delete: "Delete draft" }[action]}
          description={{ submit: "An approver will check the values against the official source.", approve: `Confirm you checked the values against: ${v.officialSource}. From ${formatDate(v.effectiveFrom)} every firm's calculations use this version, open due dates move, and affected firms are notified.`,
            reject: "The version will not be used. Its author sees your reason.", delete: "The draft is removed. Approved versions cannot be deleted." }[action]}
          confirmLabel={{ submit: "Send", approve: "Approve", reject: "Reject", delete: "Delete" }[action]} tone={action === "approve" ? "success" : action === "submit" ? "primary" : "danger"}
          commentLabel={action === "approve" ? "Comment (optional)" : action === "reject" ? "Reason" : undefined} commentRequired={action === "reject"}
          onConfirm={async (comment) => {
            const next = action === "delete" ? await api.del<Rule>(`/tax-rules/versions/${v.id}`) : await api.post<Rule>(`/tax-rules/versions/${v.id}/${action}`, action === "submit" ? undefined : { comment: comment || null });
            store(next);
            void queryClient.invalidateQueries({ queryKey: ["rule-impact"] });
            toast.success("Done");
          }} />
      )}
    </div>
  );
}

function ImpactCard({ versionId }: { versionId: string }) {
  const impact = useQuery({ queryKey: ["rule-impact", versionId], queryFn: () => api.get<Impact>(`/tax-rules/versions/${versionId}/impact`) });
  const d = impact.data;
  return (
    <Card>
      <CardHeader title="What this affects" description="Work already calculated from the rule for dates this version covers." />
      {impact.isError ? <ErrorState error={impact.error} /> : !d ? <Skeleton className="m-5 h-16" /> : d.firms.length === 0 && d.ownItems.length === 0 ? <p className="px-5 py-6 text-sm text-muted">Nothing calculated so far uses it.</p> : (
        <>
          {d.firms.length > 0 && <Table>
            <thead><tr><Th>Firm</Th><Th className="text-right">Clients</Th><Th className="text-right">Drafts to recalculate</Th><Th className="text-right">Finished work to review</Th><Th className="text-right">Open due dates</Th></tr></thead>
            <tbody>{d.firms.map((f) => <tr key={f.firm}><Td>{f.firm}</Td><Td className="text-right">{f.clients}</Td><Td className="text-right">{f.drafts}</Td><Td className="text-right">{f.finalised}</Td><Td className="text-right">{f.openDueDates}</Td></tr>)}</tbody>
          </Table>}
          {d.ownItems.length > 0 && <ul className="divide-y divide-line text-sm">{d.ownItems.slice(0, 50).map((i) => (
            <li key={`${i.type}${i.entityId}`} className="flex justify-between gap-3 px-5 py-2.5"><span><Link className="text-emerald hover:underline" to={`/clients/${i.clientId}`}>{i.client}</Link> · {i.label}</span>{i.finalised ? <Badge tone="warning">Finished: review</Badge> : <Badge>Draft</Badge>}</li>))}</ul>}
        </>
      )}
    </Card>
  );
}

function Editor({ rule, version, initial, onClose, onSaved }: { rule: Rule; version: Version | null; initial: Draft; onClose: () => void; onSaved: (r: Rule, versionId: string) => void }) {
  const [d, setD] = useState(initial);
  const [busy, setBusy] = useState(false);
  const [errors, setErrors] = useState<Record<string, string>>({});
  const set = (k: keyof Draft, v: Json) => setD({ ...d, [k]: v });
  const text = (k: "effectiveFrom" | "effectiveTo" | "appliesTo" | "legalReference" | "officialSource", label: string, o: { type?: string; required?: boolean; hint?: string } = {}) => (
    <Field label={label} htmlFor={`v-${k}`} required={o.required} hint={o.hint} error={errors[k]}><Input id={`v-${k}`} type={o.type} value={d[k]} onChange={(e) => set(k, e.target.value)} aria-invalid={!!errors[k]} /></Field>
  );
  const save = async () => {
    setBusy(true);
    setErrors({});
    await attempt(async () => {
      const body = { ...d, effectiveFrom: d.effectiveFrom || null, effectiveTo: d.effectiveTo || null, changeNote: d.changeNote.trim() || null };
      try {
        const next = version ? await api.put<Rule>(`/tax-rules/versions/${version.id}`, body) : await api.post<Rule>(`/tax-rules/${rule.id}/versions`, body);
        toast.success("Draft saved. Check the test cases, then send it for approval.");
        onSaved(next, version?.id ?? [...next.versions].sort((a, b) => b.versionNo - a.versionNo)[0].id);
      } catch (e) {
        if (e instanceof ApiError) setErrors(Object.fromEntries(e.fieldErrors.map((f) => [f.field, f.message])));
        throw e;
      }
    });
    setBusy(false);
  };
  return (
    <Card>
      <CardHeader title={version ? `Edit draft version ${version.versionNo}` : "Draft a new version"} description="Nothing changes for calculations until this version is approved." />
      <div className="space-y-6 p-5">
        <div className="grid gap-4 sm:grid-cols-2">
          {text("effectiveFrom", "Effective from", { type: "date", required: true, hint: "The date in the notification, not today" })}
          {text("effectiveTo", "Effective to", { type: "date", hint: "Leave blank if it continues" })}
          {text("legalReference", "Section or notification number", { required: true })}
          {text("officialSource", "Official source", { required: true, hint: "Where the approver can check it" })}
          {text("appliesTo", "Applies to")}
          <Field label="What changed" htmlFor="v-note"><Textarea id="v-note" rows={2} value={d.changeNote} onChange={(e) => set("changeNote", e.target.value)} /></Field>
        </div>
        <section><h3 className="mb-2 font-semibold">Values</h3><JsonEditor value={d.parameters} onChange={(v) => set("parameters", v)} />{errors.parameters && <p role="alert" className="mt-1 text-xs text-danger">{errors.parameters}</p>}</section>
        <section><h3 className="font-semibold">Test cases</h3><p className="mb-2 text-sm text-muted">Give at least one example with the answer from the official source.</p><JsonEditor value={d.testCases} onChange={(v) => set("testCases", v)} />{errors.testCases && <p role="alert" className="mt-1 text-xs text-danger">{errors.testCases}</p>}</section>
        <div className="flex justify-end gap-2"><Button variant="secondary" onClick={onClose}>Cancel</Button><Button loading={busy} onClick={save}>Save draft</Button></div>
      </div>
    </Card>
  );
}
