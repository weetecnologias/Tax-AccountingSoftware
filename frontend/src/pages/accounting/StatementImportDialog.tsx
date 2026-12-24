import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Loader2, Upload } from "lucide-react";
import { useEffect, useState } from "react";
import { toast } from "sonner";
import { Button, Dialog, Field, Select, Table, Td } from "@/components/ui";
import { useAccounts } from "@/hooks/useAccounting";
import { ApiError, api } from "@/lib/api";
import type { Job } from "@/pages/settings/JobsTab";
import type { BankImport } from "@/types/accounting";
import { BANK_LABELS } from "./BankTab";

const MEANINGS = [["DATE", "Date"], ["DESCRIPTION", "Description"], ["WITHDRAWAL", "Money out"], ["DEPOSIT", "Money in"], ["AMOUNT", "Amount (one column)"], ["DRCR", "Dr / Cr"], ["BALANCE", "Balance"], ["REFERENCE", "Cheque or reference"], ["VALUE_DATE", "Value date"]] as const;
type Layout = { header: string[]; start: number; columns: Record<string, number>; dateFormat: string | null; negativeIsDeposit: boolean };
type Preview = { rows: string[][]; totalRows: number; layout: Layout; recognised: boolean; saved: boolean; dateFormats: string[] };
type Upload = { statement: BankImport | null; autoMatched: number; jobId: string | null };

export function StatementImportDialog({ clientId, onClose, onDone }: { clientId: string; onClose: () => void; onDone: (id: string) => void }) {
  const queryClient = useQueryClient();
  const accounts = useAccounts(clientId);
  // Bank ledgers first (and selected by default), then other asset ledgers such as cash.
  const banks = (accounts.data ?? [])
    .filter((a) => !a.group && a.active && a.accountType === "ASSET" && (a.subtype === "BANK" || a.subtype === "CASH"))
    .sort((a, b) => (a.subtype === b.subtype ? a.code.localeCompare(b.code) : a.subtype === "BANK" ? -1 : 1));
  const [picked, setPicked] = useState("");
  const ledger = picked || banks[0]?.id || "";
  const [file, setFile] = useState<File | null>(null);
  const [layout, setLayout] = useState<Layout | null>(null);
  const [remember, setRemember] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [jobId, setJobId] = useState<string | null>(null);
  const fail = (e: unknown) => setError(e instanceof ApiError ? (e.fieldErrors[0]?.message ?? e.message) : "The file could not be read");
  const form = () => { const fd = new FormData(); fd.append("file", file!); fd.append("clientId", clientId); fd.append("ledgerAccountId", ledger); return fd; };

  const preview = useMutation({
    mutationFn: () => api.post<Preview>("/bank-reconciliation/statements/preview", form()),
    onSuccess: (p) => setLayout(p.recognised ? null : p.layout), onError: fail,
  });
  const { mutate: look, reset } = preview;
  // eslint-disable-next-line react-hooks/exhaustive-deps
  useEffect(() => { setError(null); setLayout(null); if (file && ledger) look(); else reset(); }, [file, ledger]);

  const finish = async (id: string) => { await queryClient.invalidateQueries({ queryKey: ["accounting", clientId, "bank"] }); onDone(id); };
  const upload = useMutation({
    mutationFn: () => {
      const fd = form();
      if (layout) { fd.append("layout", JSON.stringify({ ...layout, header: [] })); fd.append("remember", String(remember)); }
      return api.post<Upload>("/bank-reconciliation/statements", fd);
    },
    onSuccess: (r) => {
      if (r.jobId) { setJobId(r.jobId); return; }
      const s = r.statement!;
      toast.success(`${s.lineCount} transactions imported (${BANK_LABELS[s.bankFormat] ?? s.bankFormat} layout), ${r.autoMatched} matched automatically`);
      for (const w of s.warnings) toast.warning(w);
      void finish(s.id);
    },
    onError: fail,
  });
  const job = useQuery({ queryKey: ["job", jobId], queryFn: () => api.get<Job>(`/jobs/${jobId}`), enabled: !!jobId, refetchInterval: (q) => (q.state.data?.status === "DONE" || q.state.data?.status === "FAILED" ? false : 1500) });
  const state = job.data?.status, result = job.data?.result;
  useEffect(() => {
    if (state !== "DONE" || !result) return;
    toast.success(`${String(result.transactions)} transactions imported, ${String(result.autoMatched)} matched automatically`);
    void finish(String(result.statementId));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [state]);

  const p = preview.data;
  const setColumn = (index: number, meaning: string) => {
    if (!layout) return;
    const columns = Object.fromEntries(Object.entries(layout.columns).filter(([k, i]) => k !== meaning && i !== index));
    if (meaning) columns[meaning] = index;
    setLayout({ ...layout, columns });
  };
  const has = (m: string) => !!layout && m in layout.columns;
  const complete = !layout || (has("DATE") && has("DESCRIPTION") && (has("AMOUNT") || (has("WITHDRAWAL") && has("DEPOSIT"))));
  const width = Math.max(0, ...(p?.rows.map((r) => r.length) ?? []));

  if (jobId) return (
    <Dialog open onOpenChange={(o) => !o && onClose()} title="Importing the statement" footer={<Button variant="secondary" onClick={onClose}>{state === "FAILED" ? "Close" : "Continue in the background"}</Button>}>
      {state === "FAILED" ? <p role="alert" className="text-sm text-danger">{job.data?.lastError}</p>
        : <p className="flex items-center gap-2 text-sm"><Loader2 className="h-4 w-4 animate-spin" /> This is a long statement. You can leave this screen; it will appear in the list when it is ready.</p>}
    </Dialog>
  );
  return (
    <Dialog open wide={!!layout} onOpenChange={(o) => !o && onClose()} title="Import bank statement" description="Most bank files are read as they are. For the others you say once what each column means."
      footer={<><Button variant="secondary" onClick={onClose}>Cancel</Button><Button loading={upload.isPending} disabled={!p || !complete || preview.isPending} onClick={() => { setError(null); upload.mutate(); }}><Upload className="h-4 w-4" /> Import</Button></>}>
      <div className="space-y-4">
        <Field label="Bank ledger" htmlFor="b-ledger" hint="The chart-of-accounts ledger this statement belongs to">
          <Select id="b-ledger" value={ledger} onChange={(e) => setPicked(e.target.value)}>{banks.map((a) => <option key={a.id} value={a.id}>{a.code} · {a.name}</option>)}</Select>
        </Field>
        <Field label="Statement file" htmlFor="b-file" required error={error ?? undefined}>
          <input id="b-file" type="file" accept=".csv,.xls,.xlsx,.txt,.pdf" onChange={(e) => setFile(e.target.files?.[0] ?? null)}
            className="block w-full text-sm file:mr-3 file:cursor-pointer file:rounded-md file:border-0 file:bg-mint file:px-3 file:py-2 file:text-sm file:font-medium file:text-primary" />
        </Field>
        {preview.isPending && <p className="flex items-center gap-2 text-sm text-muted"><Loader2 className="h-4 w-4 animate-spin" /> Reading the file…</p>}
        {p && !layout && <p className="flex flex-wrap items-center gap-2 text-sm text-emerald">{p.saved ? "Your saved columns fit this file." : "The columns of this file are known."}
          <button type="button" className="text-primary underline" onClick={() => setLayout(p.layout)}>Set the columns myself</button></p>}
        {p && layout && <>
          <div className="grid gap-3 sm:grid-cols-3">
            <Field label="First transaction row" htmlFor="b-start"><Select id="b-start" value={layout.start} onChange={(e) => setLayout({ ...layout, start: Number(e.target.value) })}>
              {p.rows.map((r, i) => <option key={i} value={i}>{i + 1}: {r.filter(Boolean).join(" · ").slice(0, 40)}</option>)}</Select></Field>
            <Field label="Dates look like" htmlFor="b-date"><Select id="b-date" value={layout.dateFormat ?? ""} onChange={(e) => setLayout({ ...layout, dateFormat: e.target.value || null })}>
              <option value="">Work it out (day first)</option>{p.dateFormats.map((f) => <option key={f} value={f}>{f}</option>)}</Select></Field>
            {has("AMOUNT") && !has("DRCR") && <Field label="A minus sign means" htmlFor="b-sign"><Select id="b-sign" value={String(layout.negativeIsDeposit)} onChange={(e) => setLayout({ ...layout, negativeIsDeposit: e.target.value === "true" })}>
              <option value="false">Money out</option><option value="true">Money in</option></Select></Field>}
          </div>
          <div className="max-h-80 overflow-auto rounded-md border border-line">
            <Table>
              <thead className="sticky top-0 bg-surface"><tr>{Array.from({ length: width }, (_, i) => (
                <th key={i} className="min-w-32 p-1.5"><Select aria-label={`Meaning of column ${i + 1}`} value={Object.entries(layout.columns).find(([, c]) => c === i)?.[0] ?? ""} onChange={(e) => setColumn(i, e.target.value)}>
                  <option value="">Not used</option>{MEANINGS.map(([v, l]) => <option key={v} value={v}>{l}</option>)}</Select></th>))}</tr></thead>
              <tbody>{p.rows.slice(Math.max(0, layout.start - 2), layout.start + 8).map((r, i) => {
                const no = Math.max(0, layout.start - 2) + i;
                return <tr key={no} className={no < layout.start ? "text-muted" : undefined}>{Array.from({ length: width }, (_, c) => <Td key={c} className="max-w-52 truncate text-xs">{r[c] ?? ""}</Td>)}</tr>;
              })}</tbody>
            </Table>
          </div>
          {!complete && <p className="text-sm text-muted">Choose the date, the description, and either money out and money in or one amount column.</p>}
          <label className="flex items-center gap-2 text-sm"><input type="checkbox" className="h-4 w-4 accent-emerald" checked={remember} onChange={(e) => setRemember(e.target.checked)} /> Use these columns for this bank ledger from now on</label>
        </>}
        <p className="text-xs text-muted">Re-importing an overlapping statement only adds transactions that are not already present.</p>
      </div>
    </Dialog>
  );
}
