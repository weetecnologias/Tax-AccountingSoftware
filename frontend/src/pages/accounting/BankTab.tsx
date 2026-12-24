import { useQuery } from "@tanstack/react-query";
import { Upload } from "lucide-react";
import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { EmptyState, ErrorState, LoadingRows, StatusBadge } from "@/components/common";
import { Badge, Button, Card, CardHeader, Table, Td, Th } from "@/components/ui";
import { api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatINR } from "@/lib/money";
import { formatDate, formatDateTime } from "@/lib/utils";
import type { BankImport } from "@/types/accounting";
import { StatementImportDialog } from "./StatementImportDialog";

export const BANK_LABELS: Record<string, string> = { HDFC: "HDFC Bank", ICICI: "ICICI Bank", SBI: "SBI", AXIS: "Axis Bank", KOTAK: "Kotak", GENERIC: "Generic", CUSTOM: "Your own" };

export function BankTab({ clientId, closed }: { clientId: string; closed: boolean }) {
  const { can } = useAuth();
  const navigate = useNavigate();
  const [open, setOpen] = useState(false);
  const list = useQuery({ queryKey: ["accounting", clientId, "bank"], queryFn: () => api.get<BankImport[]>(`/bank-reconciliation/statements?clientId=${clientId}`) });
  return (
    <Card>
      <CardHeader title="Bank reconciliation" description="Import a statement, match it with posted entries, then have a reviewer sign off."
        actions={can("ACCOUNTING_WRITE") && !closed && <Button size="sm" onClick={() => setOpen(true)}><Upload className="h-4 w-4" /> Import statement</Button>} />
      {list.isError ? <ErrorState error={list.error} onRetry={() => list.refetch()} /> : (
        <>
          <Table>
            <thead><tr><Th>Statement</Th><Th>Bank ledger</Th><Th>Period</Th><Th className="text-right">Closing balance</Th><Th>Progress</Th><Th>Status</Th></tr></thead>
            <tbody>
              {list.isPending ? <LoadingRows cols={6} rows={2} /> : list.data?.map((s) => (
                <tr key={s.id} className="cursor-pointer hover:bg-mint/40" onClick={() => navigate(`/accounting/bank/${s.id}`)}>
                  <Td><p className="font-medium">{s.originalFilename}</p><p className="text-xs text-muted">{BANK_LABELS[s.bankFormat] ?? s.bankFormat} layout · imported {formatDateTime(s.importedAt)}</p></Td>
                  <Td className="text-xs">{s.ledgerAccountName}</Td>
                  <Td className="whitespace-nowrap">{formatDate(s.periodFrom)} – {formatDate(s.periodTo)}</Td>
                  <Td className="text-right font-mono">{s.closingBalance ? formatINR(s.closingBalance) : "—"}</Td>
                  <Td className="text-xs">
                    <Badge tone="success">{s.matched} matched</Badge>{" "}
                    {s.unmatched > 0 && <Badge tone="warning">{s.unmatched} open</Badge>}{" "}
                    {s.excluded > 0 && <Badge>{s.excluded} excluded</Badge>}
                  </Td>
                  <Td><StatusBadge status={s.status === "RECONCILED" ? "APPROVED" : "REVIEW_REQUIRED"} /></Td>
                </tr>
              ))}
            </tbody>
          </Table>
          {list.data?.length === 0 && <EmptyState title="No statements imported" description="CSV, Excel and PDF statements from HDFC, ICICI, SBI, Axis, Kotak and most other banks are read as they are. For any other file you choose the columns once." />}
        </>
      )}
      {open && <StatementImportDialog clientId={clientId} onClose={() => setOpen(false)} onDone={(id) => navigate(`/accounting/bank/${id}`)} />}
    </Card>
  );
}
