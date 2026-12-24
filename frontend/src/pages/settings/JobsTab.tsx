import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { EmptyState, ErrorState, LoadingRows } from "@/components/common";
import { attempt } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Select, Table, Td, Th } from "@/components/ui";
import { api, qs } from "@/lib/api";
import { formatDateTime, humanize } from "@/lib/utils";

export type Job = { id: string; title: string; status: "QUEUED" | "RUNNING" | "DONE" | "FAILED"; attempts: number; maxAttempts: number; runAt: string; progress: string | null;
  result: Record<string, unknown> | null; lastError: string | null; createdBy: string | null; createdAt: string; finishedAt: string | null };
const TONE = { QUEUED: "neutral", RUNNING: "info", DONE: "success", FAILED: "danger" } as const;

export function JobsTab() {
  const [status, setStatus] = useState("");
  const queryClient = useQueryClient();
  const q = useQuery({ queryKey: ["jobs", status], queryFn: () => api.get<Job[]>(`/jobs${qs({ status })}`), refetchInterval: 5000 });
  return (
    <Card>
      <CardHeader title="Background work" description="Emails, large imports and re-encryption. Failed work is tried again by itself with growing pauses; what still fails waits here."
        actions={<Select aria-label="Status" value={status} onChange={(e) => setStatus(e.target.value)}><option value="">All</option><option value="FAILED">Failed</option><option value="QUEUED">Waiting</option><option value="RUNNING">Running</option><option value="DONE">Done</option></Select>} />
      {q.isError ? <ErrorState error={q.error} /> : <Table>
        <thead><tr><Th>Work</Th><Th>Status</Th><Th>Tries</Th><Th>Started by</Th><Th>Created</Th><Th /></tr></thead>
        <tbody>{!q.data ? <LoadingRows cols={6} /> : q.data.map((j) => (
          <tr key={j.id}>
            <Td><p className="font-medium">{j.title}</p>{j.lastError ? <p className="max-w-lg text-xs break-words text-danger">{j.lastError}</p> : j.progress && <p className="text-xs text-muted">{j.progress}</p>}</Td>
            <Td><Badge tone={TONE[j.status]}>{humanize(j.status)}</Badge></Td><Td>{j.attempts} of {j.maxAttempts}</Td><Td>{j.createdBy ?? "System"}</Td><Td className="whitespace-nowrap text-muted">{formatDateTime(j.createdAt)}</Td>
            <Td className="text-right">{j.status === "FAILED" && <Button size="sm" variant="secondary" onClick={() => attempt(async () => { await api.post(`/jobs/${j.id}/retry`); await queryClient.invalidateQueries({ queryKey: ["jobs"] }); }, "Queued again")}>Try again</Button>}</Td>
          </tr>))}</tbody></Table>}
      {q.data?.length === 0 && <EmptyState title="Nothing here" description="No background work with this status." />}
    </Card>
  );
}
