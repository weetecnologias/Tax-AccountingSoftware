import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { EmptyState, ErrorState, Skeleton } from "@/components/common";
import { attempt } from "@/components/form-dialog";
import { Badge, Button, Dialog, Input, Table, Td, Th } from "@/components/ui";
import { api, qs } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatINR, normaliseAmount, paiseToString, toPaise } from "@/lib/money";
import { formatDate } from "@/lib/utils";
import { amt } from "./ReportTabs";

type Entry = { lineId: string; entryNumber: string; date: string; narration: string; amount: string; allocated: string; free: string; allocations: { invoiceId: string; amount: string }[] };
type Bill = { invoiceId: string; number: string; date: string; dueDate: string; total: string; settled: string; open: string; overdue: boolean };
type Position = { partyName: string; entries: Entry[]; bills: Bill[]; openBills: string; unallocated: string };

/** Which receipt or payment settled which bill of one customer or vendor. */
export function SettleDialog({ clientId, partyId, kind, onClose }: { clientId: string; partyId: string; kind: "RECEIVABLE" | "PAYABLE"; onClose: () => void }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const key = ["accounting", clientId, "settlement", partyId, kind];
  const q = useQuery({ queryKey: key, queryFn: () => api.get<Position>(`/accounting/settlements${qs({ clientId, partyId, kind })}`) });
  const [editing, setEditing] = useState<string | null>(null);
  const [amounts, setAmounts] = useState<Record<string, string>>({});
  const d = q.data;
  const word = kind === "RECEIVABLE" ? "receipt" : "payment";
  const done = (p: Position) => { queryClient.setQueryData(key, p); void queryClient.invalidateQueries({ queryKey: ["accounting", clientId, "ageing"] }); setEditing(null); };
  const entry = d?.entries.find((e) => e.lineId === editing);
  const own = (id: string) => toPaise(entry?.allocations.find((a) => a.invoiceId === id)?.amount) ?? 0n;
  const left = entry ? (toPaise(entry.amount) ?? 0n) - Object.values(amounts).reduce((s, a) => s + (toPaise(a) ?? 0n), 0n) : 0n;
  const open = (e: Entry) => { setAmounts(Object.fromEntries(e.allocations.map((a) => [a.invoiceId, a.amount]))); setEditing(e.lineId); };
  const save = () => attempt(async () => done(await api.put<Position>("/accounting/settlements", { clientId, partyId, kind, lineId: editing, allocations: Object.entries(amounts).filter(([, a]) => normaliseAmount(a)).map(([invoiceId, amount]) => ({ invoiceId, amount: normaliseAmount(amount) })) })), "Saved");
  return (
    <Dialog open wide onOpenChange={(o) => !o && onClose()} title={d ? `Bills of ${d.partyName}` : "Bills"} description={`Link each ${word} to the bills it settles. The books do not change; ageing follows the links.`}
      footer={entry ? <><Button variant="secondary" onClick={() => setEditing(null)}>Back</Button><Button disabled={left < 0n} onClick={save}>Save links</Button></>
        : <>{can("ACCOUNTING_WRITE") && d && d.unallocated !== "0.00" && d.openBills !== "0.00" && <Button variant="secondary" onClick={() => attempt(async () => done(await api.post<Position>("/accounting/settlements/oldest-first", { clientId, partyId, kind })), "Linked, oldest bills first")}>Link the rest, oldest first</Button>}
          <Button onClick={onClose}>Done</Button></>}>
      {q.isError ? <ErrorState error={q.error} /> : !d ? <Skeleton className="h-40" /> : (
        <div className="space-y-5">
          {entry && <p className={`rounded-md px-3 py-2 text-sm ${left < 0n ? "bg-danger-soft text-danger" : "bg-mint text-primary"}`}>
            {entry.entryNumber} of {formatDate(entry.date)}, ₹{formatINR(entry.amount)}: {left < 0n ? `₹${formatINR(paiseToString(-left))} too much` : `₹${formatINR(paiseToString(left))} not linked`}</p>}
          <Table>
            <thead><tr><Th>Bill</Th><Th>Due</Th><Th className="text-right">Total</Th><Th className="text-right">Open</Th>{entry && <Th className="text-right">From this {word}</Th>}</tr></thead>
            <tbody>{d.bills.filter((b) => !entry || (toPaise(b.open) ?? 0n) + own(b.invoiceId) > 0n).map((b) => (
              <tr key={b.invoiceId}>
                <Td className="font-mono text-xs">{b.number}<p className="font-sans text-muted">{formatDate(b.date)}</p></Td><Td>{formatDate(b.dueDate)} {b.overdue && <Badge tone="danger">Overdue</Badge>}</Td>
                <Td className={amt}>{formatINR(b.total)}</Td><Td className={amt}>{b.open === "0.00" ? <Badge tone="success">Settled</Badge> : formatINR(b.open)}</Td>
                {entry && <Td className="w-40"><Input aria-label={`Amount for ${b.number}`} inputMode="decimal" className="text-right font-mono" value={amounts[b.invoiceId] ?? ""} placeholder={paiseToString((toPaise(b.open) ?? 0n) + own(b.invoiceId))}
                  onChange={(e) => setAmounts({ ...amounts, [b.invoiceId]: e.target.value })} /></Td>}
              </tr>))}</tbody>
          </Table>
          {d.bills.length === 0 && <EmptyState title="No bills" description="There are no posted invoices for this party." />}
          {!entry && d.entries.length > 0 && <Table>
            <thead><tr><Th>{word === "receipt" ? "Receipt" : "Payment"}</Th><Th>Narration</Th><Th className="text-right">Amount</Th><Th className="text-right">Not linked</Th><Th /></tr></thead>
            <tbody>{d.entries.map((e) => (
              <tr key={e.lineId}><Td className="font-mono text-xs">{e.entryNumber}<p className="font-sans text-muted">{formatDate(e.date)}</p></Td><Td className="max-w-60 truncate">{e.narration}</Td>
                <Td className={amt}>{formatINR(e.amount)}</Td><Td className={amt}>{formatINR(e.free, { blankZero: true })}</Td>
                <Td className="text-right">{can("ACCOUNTING_WRITE") && <Button size="sm" variant="secondary" onClick={() => open(e)}>{e.allocations.length ? "Change" : "Link"}</Button>}</Td></tr>))}</tbody>
          </Table>}
        </div>
      )}
    </Dialog>
  );
}
