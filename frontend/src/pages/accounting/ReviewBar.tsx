import { useQuery, useQueryClient } from "@tanstack/react-query";
import { FileSpreadsheet, FileText, History } from "lucide-react";
import { useState } from "react";
import { attempt, FormDialog } from "@/components/form-dialog";
import { EmptyState, LoadingRows } from "@/components/common";
import { Badge, Button, Dialog, Table, Td, Th } from "@/components/ui";
import { api, downloadFile, qs } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatDateTime } from "@/lib/utils";
import type { ExportSpec } from "./ReportTabs";

export type ReportVersion = { id: string; report: string; title: string; period: string; versionNo: number; status: "PREPARED" | "REVIEWED" | "RETURNED"; preparedBy: string; preparedAt: string;
  reviewedBy: string | null; reviewedAt: string | null; comment: string | null; selfReviewed: boolean; canReview: boolean };
const STATUS = { PREPARED: ["warning", "Waiting for review"], REVIEWED: ["success", "Reviewed"], RETURNED: ["danger", "Returned"] } as const;

/** Whether these figures were reviewed, and the next step for the person looking at them. */
export function ReviewBar({ clientId, spec }: { clientId: string; spec: ExportSpec }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const [reviewing, setReviewing] = useState<"approve" | "return" | null>(null);
  const [history, setHistory] = useState(false);
  const q = useQuery({ queryKey: ["accounting", clientId, "report-state", spec.report, spec.params], queryFn: () => api.get<{ latest: ReportVersion | null; changed: boolean }>(`/accounting/report-versions/state${qs({ clientId, report: spec.report, ...spec.params })}`) });
  if (!q.data) return null;
  const { latest: v, changed } = q.data;
  const refresh = () => queryClient.invalidateQueries({ queryKey: ["accounting", clientId, "report-state"] });
  const canPrepare = can("ACCOUNTING_WRITE") && (!v || changed || v.status === "RETURNED");
  return (
    <div className="flex flex-wrap items-center gap-x-3 gap-y-2 border-b border-line bg-page/60 px-5 py-2.5 text-sm">
      {!v ? <span className="text-muted">Not reviewed yet.</span> : (
        <>
          <Badge tone={STATUS[v.status][0]}>Version {v.versionNo} · {STATUS[v.status][1]}</Badge>
          <span className="text-muted">
            Prepared by {v.preparedBy}{v.reviewedBy ? `, ${v.status === "RETURNED" ? "returned" : v.selfReviewed ? "approved without a second person" : "reviewed"} by ${v.reviewedBy} on ${formatDateTime(v.reviewedAt)}` : ` on ${formatDateTime(v.preparedAt)}`}
            {v.comment ? `: “${v.comment}”` : ""}
          </span>
          {changed && <span className="font-medium text-danger">The books have changed since this version.</span>}
        </>
      )}
      <span className="ml-auto flex flex-wrap gap-2">
        {v?.canReview && !changed && <>
          <Button size="sm" variant="secondary" onClick={() => setReviewing("return")}>Return</Button>
          <Button size="sm" onClick={() => setReviewing("approve")}>Approve version {v.versionNo}</Button>
        </>}
        {canPrepare && <Button size="sm" variant="secondary" onClick={() => attempt(async () => { await api.post("/accounting/report-versions", { clientId, report: spec.report, params: spec.params }); await refresh(); }, "Sent for review")}>Send for review</Button>}
        <Button size="sm" variant="ghost" onClick={() => setHistory(true)}><History className="h-4 w-4" /> Versions</Button>
      </span>
      {reviewing && v && <FormDialog title={reviewing === "approve" ? `Approve version ${v.versionNo}` : `Return version ${v.versionNo}`} submitLabel={reviewing === "approve" ? "Approve" : "Return"} tone={reviewing === "approve" ? "primary" : "danger"}
        fields={[{ name: "comment", label: reviewing === "approve" ? "Note (optional)" : "What needs to change", type: "textarea", required: reviewing === "return", max: 1000 }]} onClose={() => setReviewing(null)}
        onSubmit={async (x) => { await api.post(`/accounting/report-versions/${v.id}/review`, { approve: reviewing === "approve", comment: x.comment || null }); await refresh(); }} />}
      {history && <VersionsDialog clientId={clientId} onClose={() => setHistory(false)} />}
    </div>
  );
}

function VersionsDialog({ clientId, onClose }: { clientId: string; onClose: () => void }) {
  const q = useQuery({ queryKey: ["accounting", clientId, "report-state", "all"], queryFn: () => api.get<ReportVersion[]>(`/accounting/report-versions?clientId=${clientId}`) });
  const get = (v: ReportVersion, format: string) => attempt(() => downloadFile(`/accounting/report-versions/${v.id}/export?format=${format}`, `report-v${v.versionNo}.${format}`));
  return (
    <Dialog open wide onOpenChange={(o) => !o && onClose()} title="Report versions" description="Each version keeps the figures it was reviewed with, whatever happens in the books later." footer={<Button variant="secondary" onClick={onClose}>Close</Button>}>
      <Table>
        <thead><tr><Th>Report</Th><Th>Status</Th><Th>Prepared</Th><Th>Reviewed</Th><Th /></tr></thead>
        <tbody>{!q.data ? <LoadingRows cols={5} rows={3} /> : q.data.map((v) => (
          <tr key={v.id}>
            <Td><p className="font-medium">{v.title} · version {v.versionNo}</p><p className="text-xs text-muted">{v.period}</p></Td>
            <Td><Badge tone={STATUS[v.status][0]}>{STATUS[v.status][1]}</Badge></Td>
            <Td>{v.preparedBy}<p className="text-xs text-muted">{formatDateTime(v.preparedAt)}</p></Td>
            <Td>{v.reviewedBy ?? "—"}{v.reviewedAt && <p className="text-xs text-muted">{formatDateTime(v.reviewedAt)}</p>}</Td>
            <Td className="text-right whitespace-nowrap">
              <Button size="icon" variant="ghost" aria-label={`PDF of version ${v.versionNo}`} onClick={() => get(v, "pdf")}><FileText className="h-4 w-4" /></Button>
              <Button size="icon" variant="ghost" aria-label={`Excel of version ${v.versionNo}`} onClick={() => get(v, "xlsx")}><FileSpreadsheet className="h-4 w-4" /></Button>
            </Td>
          </tr>))}</tbody>
      </Table>
      {q.data?.length === 0 && <EmptyState title="No versions yet" description="Open a report and choose “Send for review”." />}
    </Dialog>
  );
}
