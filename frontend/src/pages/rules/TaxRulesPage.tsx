import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus, Scale } from "lucide-react";
import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { EmptyState, ErrorState, LoadingRows, PageHeader, StatusBadge } from "@/components/common";
import { FormDialog } from "@/components/form-dialog";
import { Badge, Button, Card, Field, Input, Select, Table, Td, Th } from "@/components/ui";
import { api, qs } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatDate } from "@/lib/utils";

export type RuleSummary = {
  id: string; code: string; name: string; category: string; kind: string; currentVersionId: string | null; currentVersionNo: number | null; currentStatus: string | null;
  effectiveFrom: string | null; effectiveTo: string | null; legalReference: string | null; awaitingReview: number; drafts: number;
};
export const CATEGORIES: Record<string, string> = { GST: "GST", INCOME_TAX: "Income tax", TDS: "TDS", TCS: "TCS", DUE_DATE: "Due dates", DEPRECIATION: "Depreciation" };
const KINDS = [["VALUES", "Named values (limits, rates)"], ["SLAB_TAX", "Tax slabs"], ["RATE_THRESHOLD", "TDS/TCS rate with thresholds"], ["LIST", "List of rows"], ["DUE_DATE", "Due date"]];
const STARTERS: Record<string, [unknown, unknown]> = {
  VALUES: [{ rate: "" }, [{ input: { field: "rate" }, expect: "" }]],
  SLAB_TAX: [{ slabs: [{ upTo: "", rate: "" }] }, [{ input: { amount: "" }, expect: "" }]],
  RATE_THRESHOLD: [{ section: "", form: "", rateIndividual: "", rateOther: "", noPanRate: "20", thresholdSingle: "", thresholdYear: "", basis: "WHOLE" }, [{ input: { amount: "", yearToDate: "0", payee: "INDIVIDUAL" }, expect: "" }]],
  LIST: [{ items: [{ key: "", value: "" }] }, [{ input: { key: "key", value: "" }, expect: "", field: "value" }]],
  DUE_DATE: [{ monthOffset: "1", day: "", overrides: [] }, [{ input: { periodEnd: "" }, expect: "" }]],
};

/** Every rate, slab, limit and due date the calculations use. */
export function TaxRulesPage() {
  const { can } = useAuth();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [category, setCategory] = useState("");
  const [on, setOn] = useState("");
  const [q, setQ] = useState("");
  const [creating, setCreating] = useState(false);
  const rules = useQuery({ queryKey: ["tax-rules", category, on], queryFn: () => api.get<RuleSummary[]>(`/tax-rules${qs({ category, on })}`) });
  const rows = rules.data?.filter((r) => `${r.name} ${r.code} ${r.legalReference ?? ""}`.toLowerCase().includes(q.toLowerCase()));
  const waiting = rules.data?.reduce((n, r) => n + r.awaitingReview, 0) ?? 0;

  return (
    <div>
      <PageHeader title="Tax rules" description="Rates, slabs, limits and due dates. A change takes effect from its own date; older periods keep the rule that applied then."
        actions={can("TAX_RULES_WRITE") && <Button onClick={() => setCreating(true)}><Plus className="h-4 w-4" /> New rule</Button>} />
      {waiting > 0 && (
        <p className="mb-5 flex items-center gap-2 rounded-md bg-warning-soft px-4 py-3 text-sm text-[#8a5a12]"><Scale className="h-4 w-4 shrink-0" aria-hidden />
          {waiting} version{waiting === 1 ? "" : "s"} waiting for approval. Check each against its official source. Returns stay provisional and cannot be approved until their rules are.</p>
      )}
      <Card>
        <div className="flex flex-wrap items-end gap-3 border-b border-line p-4">
          <Field label="Search" htmlFor="r-q" className="min-w-56 flex-1"><Input id="r-q" value={q} onChange={(e) => setQ(e.target.value)} placeholder="Name, code or section" /></Field>
          <Field label="Category" htmlFor="r-cat" className="w-48"><Select id="r-cat" value={category} onChange={(e) => setCategory(e.target.value)}><option value="">All</option>{Object.entries(CATEGORIES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}</Select></Field>
          <Field label="In force on" htmlFor="r-on" className="w-44"><Input id="r-on" type="date" value={on} onChange={(e) => setOn(e.target.value)} /></Field>
        </div>
        {rules.isError ? <ErrorState error={rules.error} onRetry={() => rules.refetch()} /> : (
          <Table>
            <thead><tr><Th>Rule</Th><Th>Category</Th><Th>In force</Th><Th>Legal reference</Th><Th>Status</Th></tr></thead>
            <tbody>
              {rules.isPending ? <LoadingRows cols={5} /> : rows!.map((r) => (
                <tr key={r.id} className="cursor-pointer hover:bg-mint/40" onClick={() => navigate(`/tax-rules/${r.id}`)}>
                  <Td><button type="button" className="cursor-pointer text-left font-medium hover:underline">{r.name}</button><p className="font-mono text-xs text-muted">{r.code}</p></Td>
                  <Td>{CATEGORIES[r.category] ?? r.category}</Td>
                  <Td className="whitespace-nowrap text-muted">{r.effectiveFrom ? `${formatDate(r.effectiveFrom)} → ${r.effectiveTo ? formatDate(r.effectiveTo) : "now"}` : "Not in force"}</Td>
                  <Td className="max-w-xs text-xs text-muted">{r.legalReference ?? "—"}</Td>
                  <Td className="space-x-1">{r.currentStatus && <StatusBadge status={r.currentStatus} />}{r.awaitingReview > 0 && r.currentStatus !== "IN_REVIEW" && <Badge tone="warning">{r.awaitingReview} in review</Badge>}{r.drafts > 0 && <Badge>{r.drafts} draft</Badge>}</Td>
                </tr>
              ))}
            </tbody>
          </Table>
        )}
        {rows?.length === 0 && <EmptyState title="No rules found" />}
      </Card>
      {creating && (
        <FormDialog title="New rule" description="For something the law adds. To change a rate that already exists, open that rule and draft a new version." submitLabel="Create draft" onClose={() => setCreating(false)}
          fields={[{ name: "name", label: "Name", required: true, max: 200 }, { name: "code", label: "Code", required: true, max: 60, hint: "e.g. TDS.LOTTERY" },
            { name: "category", label: "Category", type: "select", required: true, options: Object.entries(CATEGORIES).map(([value, label]) => ({ value, label })) },
            { name: "kind", label: "Kind of rule", type: "select", required: true, options: KINDS.map(([value, label]) => ({ value, label })) },
            { name: "effectiveFrom", label: "Effective from", type: "date", required: true }, { name: "legalReference", label: "Section or notification", required: true, max: 300 },
            { name: "officialSource", label: "Official source", required: true, max: 500, full: true }]}
          onSubmit={async (v) => {
            const [parameters, testCases] = STARTERS[v.kind];
            const r = await api.post<{ id: string }>("/tax-rules", { code: v.code.toUpperCase(), name: v.name, category: v.category, kind: v.kind,
              version: { effectiveFrom: v.effectiveFrom, effectiveTo: null, appliesTo: "All taxpayers", legalReference: v.legalReference, officialSource: v.officialSource, changeNote: null, parameters, testCases } });
            await queryClient.invalidateQueries({ queryKey: ["tax-rules"] });
            navigate(`/tax-rules/${r.id}`);
          }} />
      )}
    </div>
  );
}
