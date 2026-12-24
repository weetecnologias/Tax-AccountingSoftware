import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { ErrorState, LoadingRows } from "@/components/common";
import { attempt } from "@/components/form-dialog";
import { Button, Card, CardHeader, Field, Input, Select, Table, Td, Th } from "@/components/ui";
import { usePeriods } from "@/hooks/useAccounting";
import { api, qs } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatINR } from "@/lib/money";
import { cn } from "@/lib/utils";

type Row = { accountId: string; code: string; name: string; accountType: string; budget: string | null; actual: string; expectedToDate: string | null; variance: string | null; usedPercent: string | null };

export function BudgetsTab({ clientId }: { clientId: string }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const periods = usePeriods(clientId);
  const years = [...new Set((periods.data ?? []).map((p) => p.financialYear))].sort().reverse();
  const [fy, setFy] = useState("");
  const [edits, setEdits] = useState<Record<string, string> | null>(null);
  const [busy, setBusy] = useState(false);
  const year = Number((fy || years[0] || "").slice(0, 4));
  const key = ["accounting", clientId, "budgets", year];
  const rows = useQuery({ queryKey: key, queryFn: () => api.get<Row[]>(`/budgets${qs({ clientId, startYear: year })}`), enabled: year > 0 });
  const shown = rows.data?.filter((r) => edits || r.budget || r.actual !== "0.00");
  const save = async () => {
    setBusy(true);
    if (await attempt(async () => queryClient.setQueryData(key, await api.put<Row[]>("/budgets", { clientId, startYear: year, amounts: Object.fromEntries(Object.entries(edits!).map(([k, v]) => [k, v.replace(/,/g, "").trim()])) })), "Budget saved")) setEdits(null);
    setBusy(false);
  };
  return (
    <Card>
      <CardHeader title="Budget and actual" description="The yearly budget is spread evenly over twelve months to show what is expected by now."
        actions={<div className="flex items-end gap-2"><Field label="Year" htmlFor="bu-y"><Select id="bu-y" value={fy || years[0] || ""} disabled={!!edits} onChange={(e) => setFy(e.target.value)}>{years.map((y) => <option key={y}>{y}</option>)}</Select></Field>
          {can("ACCOUNTING_WRITE") && (edits ? <><Button variant="secondary" onClick={() => setEdits(null)}>Cancel</Button><Button loading={busy} onClick={save}>Save budget</Button></> : <Button variant="secondary" disabled={!rows.data} onClick={() => setEdits(Object.fromEntries(rows.data!.map((r) => [r.accountId, r.budget ?? ""])))}>Edit budget</Button>)}</div>} />
      {rows.isError ? <ErrorState error={rows.error} /> : <Table>
        <thead><tr><Th>Account</Th><Th className="text-right">Budget</Th><Th className="text-right">Expected by now</Th><Th className="text-right">Actual</Th><Th className="text-right">Difference</Th><Th className="text-right">Used</Th></tr></thead>
        <tbody>{!shown ? <LoadingRows cols={6} /> : shown.map((r) => { const under = r.variance?.startsWith("-"), bad = !!r.variance && r.variance !== "0.00" && (r.accountType === "EXPENSE" ? !under : under); return (
          <tr key={r.accountId}><Td>{r.code} · {r.name}</Td><Td className="text-right font-mono">{edits ? <Input aria-label={`Budget for ${r.name}`} inputMode="decimal" className="ml-auto w-36 text-right font-mono" value={edits[r.accountId] ?? ""} onChange={(e) => setEdits({ ...edits, [r.accountId]: e.target.value })} /> : r.budget ? formatINR(r.budget) : "—"}</Td>
            <Td className="text-right font-mono">{r.expectedToDate ? formatINR(r.expectedToDate) : "—"}</Td><Td className="text-right font-mono">{formatINR(r.actual)}</Td><Td className={cn("text-right font-mono", bad && "text-danger")}>{r.variance ? formatINR(r.variance) : "—"}</Td><Td className="text-right">{r.usedPercent ? `${r.usedPercent}%` : "—"}</Td></tr>); })}</tbody></Table>}
      {shown?.length === 0 && <p className="px-5 py-6 text-sm text-muted">No budget and no transactions for this year.</p>}
    </Card>
  );
}
