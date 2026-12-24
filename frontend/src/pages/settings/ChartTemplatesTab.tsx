import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Copy, Pencil, Plus, Trash2 } from "lucide-react";
import { useState } from "react";
import { ErrorState, LoadingRows, Skeleton } from "@/components/common";
import { attempt } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Dialog, Field, Input, Select, Table, Td, Th } from "@/components/ui";
import { ApiError, api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { cn, humanize } from "@/lib/utils";
import { ACCOUNT_TYPES, type AccountType } from "@/types/accounting";

type Row = { code: string; name: string; type: AccountType; group: boolean; parent: string | null; subtype: string | null; systemCode: string | null };
export type TemplateSummary = { code: string; version: number; name: string; description: string | null; entityTypes: string[]; builtIn: boolean; retired: boolean; accountCount: number };
type Template = Omit<TemplateSummary, "accountCount"> & { accounts: Row[] };
const ENTITY_TYPES = ["INDIVIDUAL", "HUF", "PROPRIETORSHIP", "PARTNERSHIP_FIRM", "LLP", "PRIVATE_LIMITED", "PUBLIC_LIMITED", "ONE_PERSON_COMPANY", "TRUST", "SOCIETY", "AOP", "BOI", "LOCAL_AUTHORITY", "ARTIFICIAL_JURIDICAL_PERSON", "GOVERNMENT"];

export const useChartTemplates = () => useQuery({ queryKey: ["chart-templates"], queryFn: () => api.get<TemplateSummary[]>("/accounting/chart-templates") });

export function ChartTemplatesTab() {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const q = useChartTemplates();
  const [open, setOpen] = useState<{ code: string; copy: boolean } | null>(null);
  const editable = can("ACCOUNTING_APPROVE");
  const refresh = () => queryClient.invalidateQueries({ queryKey: ["chart-templates"] });
  return (
    <Card>
      <CardHeader title="Charts of accounts" description="New clients start from the chart that fits their kind of entity. Copy a built-in chart to make your own; your chart is then used first." />
      {q.isError ? <ErrorState error={q.error} /> : <Table>
        <thead><tr><Th>Chart</Th><Th>For</Th><Th>Ledgers</Th><Th>Version</Th><Th /></tr></thead>
        <tbody>{!q.data ? <LoadingRows cols={5} rows={4} /> : q.data.map((t) => (
          <tr key={t.code} className={cn(t.retired && "opacity-60")}>
            <Td><p className="font-medium">{t.name} {t.builtIn ? <Badge>Built in</Badge> : t.retired ? <Badge>Retired</Badge> : <Badge tone="success">Yours</Badge>}</p>{t.description && <p className="max-w-lg text-xs text-muted">{t.description}</p>}</Td>
            <Td className="max-w-60 text-xs">{t.entityTypes.map(humanize).join(", ") || "—"}</Td><Td>{t.accountCount}</Td><Td>{t.version}</Td>
            <Td className="text-right whitespace-nowrap">{editable && <>
              <Button size="sm" variant="ghost" onClick={() => setOpen({ code: t.code, copy: true })}><Copy className="h-4 w-4" /> Copy</Button>
              {!t.builtIn && !t.retired && <Button size="sm" variant="ghost" onClick={() => setOpen({ code: t.code, copy: false })}><Pencil className="h-4 w-4" /> Edit</Button>}
              {!t.builtIn && <Button size="sm" variant="ghost" onClick={() => attempt(async () => { await (t.retired ? api.post(`/accounting/chart-templates/${t.code}/restore`) : api.del(`/accounting/chart-templates/${t.code}`)); await refresh(); }, t.retired ? "In use again" : "Retired; clients that use it keep it")}>{t.retired ? "Use again" : "Retire"}</Button>}
            </>}</Td>
          </tr>))}</tbody></Table>}
      {open && <Loader code={open.code} copy={open.copy} onClose={() => setOpen(null)} onSaved={refresh} />}
    </Card>
  );
}

function Loader({ code, copy, onClose, onSaved }: { code: string; copy: boolean; onClose: () => void; onSaved: () => Promise<unknown> }) {
  const q = useQuery({ queryKey: ["chart-templates", code], queryFn: () => api.get<Template>(`/accounting/chart-templates/${code}`), staleTime: 0, gcTime: 0 });
  return q.data ? <Editor template={q.data} copy={copy} onClose={onClose} onSaved={onSaved} /> : <Dialog open onOpenChange={(o) => !o && onClose()} title="Chart of accounts">{q.isError ? <ErrorState error={q.error} /> : <Skeleton className="h-40" />}</Dialog>;
}

function Editor({ template, copy, onClose, onSaved }: { template: Template; copy: boolean; onClose: () => void; onSaved: () => Promise<unknown> }) {
  const [name, setName] = useState(copy ? `${template.name} (ours)` : template.name);
  const [types, setTypes] = useState(template.entityTypes);
  const [rows, setRows] = useState(template.accounts);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [draft, setDraft] = useState<Row>({ code: "", name: "", type: "EXPENSE", group: false, parent: null, subtype: null, systemCode: null });
  const groups = rows.filter((r) => r.group && r.type === draft.type);
  const add = () => {
    const code = draft.code.trim().toUpperCase();
    if (!code || !draft.name.trim()) return setError("Enter a code and a name for the new account");
    if (rows.some((r) => r.code === code)) return setError(`Code ${code} is already used`);
    setError(null);
    setRows([...rows, { ...draft, code, name: draft.name.trim() }].sort((a, b) => a.code.localeCompare(b.code)));
    setDraft({ ...draft, code: "", name: "" });
  };
  const save = async () => {
    setBusy(true);
    try {
      const body = { name, description: template.description, entityTypes: types, accounts: rows, version: copy ? null : template.version };
      await (copy ? api.post("/accounting/chart-templates", body) : api.put(`/accounting/chart-templates/${template.code}`, body));
      await onSaved();
      onClose();
    } catch (e) {
      setError(e instanceof ApiError ? (e.fieldErrors[0]?.message ?? e.message) : "Could not save");
    } finally { setBusy(false); }
  };
  return (
    <Dialog open wide onOpenChange={(o) => !o && !busy && onClose()} title={copy ? "Your own chart of accounts" : `Edit ${template.name}`} description={copy ? undefined : `Saving makes version ${template.version + 1}. Clients already set up are offered the new ledgers; nothing in their books changes by itself.`}
      footer={<><span className="mr-auto text-sm text-danger" role="alert">{error}</span><Button variant="secondary" onClick={onClose}>Cancel</Button><Button loading={busy} disabled={!name.trim()} onClick={save}>Save</Button></>}>
      <div className="space-y-4">
        <Field label="Name" htmlFor="ct-name" required><Input id="ct-name" value={name} maxLength={120} onChange={(e) => setName(e.target.value)} /></Field>
        <fieldset><legend className="mb-1.5 text-sm font-medium">Used for</legend><div className="flex flex-wrap gap-x-4 gap-y-1.5 text-sm">{ENTITY_TYPES.map((t) => (
          <label key={t} className="flex items-center gap-1.5"><input type="checkbox" className="accent-emerald" checked={types.includes(t)} onChange={(e) => setTypes(e.target.checked ? [...types, t] : types.filter((x) => x !== t))} /> {humanize(t)}</label>))}</div></fieldset>
        <div className="grid items-end gap-2 rounded-md bg-page p-3 sm:grid-cols-[7rem_1fr_9rem_12rem_auto_auto]">
          <Field label="Code" htmlFor="ct-code"><Input id="ct-code" value={draft.code} maxLength={20} onChange={(e) => setDraft({ ...draft, code: e.target.value })} /></Field>
          <Field label="New account" htmlFor="ct-new"><Input id="ct-new" value={draft.name} maxLength={150} onChange={(e) => setDraft({ ...draft, name: e.target.value })} /></Field>
          <Field label="Type" htmlFor="ct-type"><Select id="ct-type" value={draft.type} onChange={(e) => setDraft({ ...draft, type: e.target.value as AccountType, parent: null })}>{ACCOUNT_TYPES.map((t) => <option key={t} value={t}>{humanize(t)}</option>)}</Select></Field>
          <Field label="Under" htmlFor="ct-parent"><Select id="ct-parent" value={draft.parent ?? ""} onChange={(e) => setDraft({ ...draft, parent: e.target.value || null })}><option value="">Top level</option>{groups.map((g) => <option key={g.code} value={g.code}>{g.code} {g.name}</option>)}</Select></Field>
          <label className="flex items-center gap-1.5 pb-2 text-sm"><input type="checkbox" className="accent-emerald" checked={draft.group} onChange={(e) => setDraft({ ...draft, group: e.target.checked })} /> Group</label>
          <Button variant="secondary" onClick={add}><Plus className="h-4 w-4" /> Add</Button>
        </div>
        <div className="max-h-96 overflow-auto rounded-md border border-line"><Table><tbody>{rows.map((r) => (
          <tr key={r.code} className={cn(r.group && "bg-page/60")}><Td className="w-24 font-mono text-xs">{r.code}</Td>
            <Td className="py-1"><Input aria-label={`Name of ${r.code}`} value={r.name} maxLength={150} className={cn("h-8", r.group && "font-semibold")} onChange={(e) => setRows(rows.map((x) => (x.code === r.code ? { ...x, name: e.target.value } : x)))} /></Td>
            <Td className="w-28 text-xs text-muted">{humanize(r.type)}</Td>
            <Td className="w-12 text-right"><Button size="icon" variant="ghost" aria-label={`Remove ${r.code}`} disabled={rows.some((x) => x.parent === r.code)} onClick={() => setRows(rows.filter((x) => x.code !== r.code))}><Trash2 className="h-4 w-4" /></Button></Td></tr>))}</tbody></Table></div>
      </div>
    </Dialog>
  );
}
