import { useQuery } from "@tanstack/react-query";
import { Fragment, useState } from "react";
import { Link } from "react-router-dom";
import { EmptyState, ErrorState, Skeleton } from "@/components/common";
import { Badge, Field, Input, Select, Table, Td, Th } from "@/components/ui";
import { useAccounts } from "@/hooks/useAccounting";
import { api, qs } from "@/lib/api";
import { downloadCsv } from "@/lib/csv";
import { formatINR } from "@/lib/money";
import { formatDate } from "@/lib/utils";
import type { ReportHeader } from "@/types/accounting";
import { PeriodSelect } from "./PeriodSelect";
import { amt, ReportFrame, useRange } from "./ReportTabs";

type Line = { journalId: string; entryNumber: string; date: string; particulars: string; narration: string; receipt: string; payment: string; balance: string; contra: boolean };
type Day = { date: string; opening: string; receipts: string; payments: string; closing: string; lines: Line[] };
type CashBook = { header: ReportHeader; code: string; name: string; bank: boolean; opening: string; days: Day[]; receipts: string; payments: string; closing: string; negativeDays: string[] };

export function CashBookTab({ clientId }: { clientId: string }) {
  const r = useRange(clientId);
  const accounts = useAccounts(clientId);
  const ledgers = (accounts.data ?? []).filter((a) => !a.group && (a.subtype === "CASH" || a.subtype === "BANK")).sort((a, b) => a.code.localeCompare(b.code));
  const [picked, setPicked] = useState("");
  const accountId = picked || ledgers[0]?.id || "";
  const q = useQuery({
    queryKey: ["accounting", clientId, "cash-book", accountId, r.from, r.to],
    queryFn: () => api.get<CashBook>(`/accounting/cash-book${qs({ clientId, accountId, from: r.from, to: r.to })}`),
    enabled: !!accountId && r.ready && r.from <= r.to,
  });
  const d = q.data;
  return (
    <ReportFrame header={d?.header} title={d ? `${d.bank ? "Bank" : "Cash"} book · ${d.name}` : "Cash and bank book"} exportSpec={{ report: "CASH_BOOK", params: { accountId, from: r.from, to: r.to } }}
      controls={<>
        <Field label="Ledger" htmlFor="cb-account"><Select id="cb-account" value={accountId} onChange={(e) => setPicked(e.target.value)}>
          {ledgers.map((a) => <option key={a.id} value={a.id}>{a.code} · {a.name}</option>)}</Select></Field>
        <PeriodSelect clientId={clientId} from={r.from} to={r.to} onPick={(f, t) => { r.setFrom(f); r.setTo(t); }} />
        <Field label="From" htmlFor="cb-from"><Input id="cb-from" type="date" value={r.from} onChange={(e) => r.setFrom(e.target.value)} /></Field>
        <Field label="To" htmlFor="cb-to"><Input id="cb-to" type="date" value={r.to} onChange={(e) => r.setTo(e.target.value)} /></Field>
      </>}
      onExport={d ? () => downloadCsv(`${d.bank ? "bank" : "cash"}-book-${r.from}-${r.to}.csv`, ["Date", "Voucher", "Particulars", "Narration", "Receipt", "Payment", "Balance"],
        [["", "", "Opening balance", "", "", "", d.opening], ...d.days.flatMap((x) => x.lines.map((l) => [l.date, l.entryNumber, l.particulars, l.narration, l.receipt, l.payment, l.balance])), ["", "", "Closing balance", "", d.receipts, d.payments, d.closing]]) : undefined}>
      {accounts.data && ledgers.length === 0 ? <EmptyState title="No cash or bank ledger" description="Give a ledger the subtype CASH or BANK in the chart of accounts." />
        : q.isError ? <ErrorState error={q.error} onRetry={() => q.refetch()} /> : !d ? <Skeleton className="m-4 h-40" /> : (
          <>
            {d.negativeDays.length > 0 && <p role="alert" className="border-b border-line bg-danger-soft px-5 py-2.5 text-sm text-danger">
              More cash was paid out than was in hand at the end of {d.negativeDays.slice(0, 5).map(formatDate).join(", ")}{d.negativeDays.length > 5 ? ` and ${d.negativeDays.length - 5} more days` : ""}. A receipt or a bank withdrawal is probably missing.</p>}
            <Table>
              <thead><tr><Th>Date</Th><Th>Voucher</Th><Th>Particulars</Th><Th className="text-right">Receipts</Th><Th className="text-right">Payments</Th><Th className="text-right">Balance</Th></tr></thead>
              <tbody>
                <tr className="bg-page"><Td colSpan={5} className="font-medium">Opening balance</Td><Td className={amt}>{formatINR(d.opening)}</Td></tr>
                {d.days.map((day) => (
                  <Fragment key={day.date}>
                    {day.lines.map((l, i) => (
                      <tr key={`${l.journalId}-${i}`}>
                        <Td className="whitespace-nowrap">{i === 0 ? formatDate(day.date) : ""}</Td>
                        <Td className="font-mono text-xs"><Link to={`/accounting/journals/${l.journalId}`} className="text-primary hover:underline">{l.entryNumber}</Link></Td>
                        <Td>{l.particulars} {l.contra && <Badge>Transfer</Badge>}<p className="max-w-md truncate text-xs text-muted">{l.narration}</p></Td>
                        <Td className={amt}>{formatINR(l.receipt, { blankZero: true })}</Td><Td className={amt}>{formatINR(l.payment, { blankZero: true })}</Td><Td className={amt}>{formatINR(l.balance)}</Td>
                      </tr>))}
                    {day.lines.length > 1 && <tr className="text-muted"><Td colSpan={3} className="text-xs">Total for {formatDate(day.date)}</Td><Td className={amt}>{formatINR(day.receipts)}</Td><Td className={amt}>{formatINR(day.payments)}</Td><Td className={amt}>{formatINR(day.closing)}</Td></tr>}
                  </Fragment>))}
                <tr className="bg-page font-semibold"><Td colSpan={3}>Closing balance</Td><Td className={amt}>{formatINR(d.receipts)}</Td><Td className={amt}>{formatINR(d.payments)}</Td><Td className={amt}>{formatINR(d.closing)}</Td></tr>
              </tbody>
            </Table>
          </>
        )}
    </ReportFrame>
  );
}
