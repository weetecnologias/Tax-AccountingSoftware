import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus } from "lucide-react";
import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { EmptyState, ErrorState, LoadingRows, StatusBadge } from "@/components/common";
import { FormDialog, blankToNull } from "@/components/form-dialog";
import { Button, Card, CardHeader, Table, Td, Th } from "@/components/ui";
import { useAssignableUsers } from "@/hooks/useReference";
import { api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatINR } from "@/lib/money";
import { todayIso } from "@/lib/periods";
import { formatDate } from "@/lib/utils";

export type Notice = { id: string; clientId: string; clientName: string; tax: string; noticeType: string; referenceNo: string; periodLabel: string | null; issuedOn: string; replyDue: string | null; demand: string | null; subject: string; status: string; reply: string | null; replyBy: string | null; approvedBy: string | null;
  repliedOn: string | null; replyReference: string | null; documentId: string | null; allowedActions: string[] };

export function NoticesTab({ clientId }: { clientId: string }) {
  const { can } = useAuth();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [adding, setAdding] = useState(false);
  const users = useAssignableUsers(undefined, adding);
  const list = useQuery({ queryKey: ["notices", clientId], queryFn: () => api.get<Notice[]>(`/notices?clientId=${clientId}`) });
  return (
    <Card>
      <CardHeader title="Notices from the department" description="Each notice becomes a dated task, gets a reply, an approval and a record of when it was answered." actions={can("TAX_WRITE") && <Button size="sm" onClick={() => setAdding(true)}><Plus className="h-4 w-4" /> Record notice</Button>} />
      {list.isError ? <ErrorState error={list.error} onRetry={() => list.refetch()} /> : (
        <Table>
          <thead><tr><Th>Notice</Th><Th>Subject</Th><Th>Issued</Th><Th>Reply by</Th><Th className="text-right">Demand</Th><Th>Status</Th></tr></thead>
          <tbody>{list.isPending ? <LoadingRows cols={6} /> : list.data.map((n) => { const late = !!n.replyDue && n.replyDue < todayIso() && !["REPLIED", "CLOSED"].includes(n.status); return (
            <tr key={n.id} className="cursor-pointer hover:bg-mint/40" onClick={() => navigate(`/notices/${n.id}`)}><Td><button type="button" className="cursor-pointer font-medium hover:underline">{n.referenceNo}</button><p className="text-xs text-muted">{n.tax === "INCOME_TAX" ? "Income tax" : n.tax} · {n.noticeType}</p></Td><Td className="max-w-sm">{n.subject}</Td><Td>{formatDate(n.issuedOn)}</Td>
              <Td className={late ? "font-medium text-danger" : ""}>{formatDate(n.replyDue)}</Td><Td className="text-right font-mono">{n.demand ? formatINR(n.demand) : "—"}</Td><Td><StatusBadge status={n.status} /></Td></tr>); })}</tbody>
        </Table>
      )}
      {list.data?.length === 0 && <EmptyState title="No notices" />}
      {adding && <FormDialog title="Record notice" onClose={() => setAdding(false)} fields={[{ name: "tax", label: "Tax", type: "select", required: true, options: ["GST", "INCOME_TAX", "TDS"].map((x) => ({ value: x, label: x === "INCOME_TAX" ? "Income tax" : x })) }, { name: "noticeType", label: "Type", required: true, max: 60, hint: "e.g. ASMT-10, DRC-01, 143(1)" }, { name: "referenceNo", label: "Reference number", required: true, max: 100 }, { name: "periodLabel", label: "Period", max: 60, hint: "e.g. FY 2025-26" },
        { name: "issuedOn", label: "Issued on", type: "date", required: true }, { name: "replyDue", label: "Reply due by", type: "date", required: true }, { name: "demand", label: "Demand (₹)", type: "amount" }, { name: "assigneeId", label: "Assign to", type: "select", options: (users.data ?? []).map((u) => ({ value: u.id, label: u.fullName })) }, { name: "subject", label: "What it says", type: "textarea", required: true, max: 500 }]}
        onSubmit={async (v) => { const n = await api.post<Notice>("/notices", { ...blankToNull(v), clientId, documentId: null }); await queryClient.invalidateQueries({ queryKey: ["notices"] }); navigate(`/notices/${n.id}`); }} />}
    </Card>
  );
}
export const noticeTitle = (n: Notice) => `${n.tax === "INCOME_TAX" ? "Income tax" : n.tax} notice ${n.referenceNo}`;
