import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus, Trash2 } from "lucide-react";
import { useState } from "react";
import { ErrorState, Skeleton } from "@/components/common";
import { attempt, FormDialog } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Table, Td, Th } from "@/components/ui";
import { api, downloadFile } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatDate, formatDateTime } from "@/lib/utils";
import type { DocumentItem, Page } from "@/types/api";

type Status = "PENDING" | "RECEIVED" | "VERIFIED" | "NOT_APPLICABLE";
type Item = { item: string; label: string; help: string | null; own: boolean; status: Status; documentId: string | null; documentName: string | null; note: string | null; expiresOn: string | null; expired: boolean;
  updatedBy: string | null; updatedAt: string | null; verifiedBy: string | null; verifiedAt: string | null; daysToExpiry: number };
type Checklist = { items: Item[]; done: number; total: number; complete: boolean };
const STATUS = { PENDING: ["neutral", "Not received"], RECEIVED: ["warning", "To be verified"], VERIFIED: ["success", "Verified"], NOT_APPLICABLE: ["neutral", "Not needed"] } as const;

/** Identity and constitution papers of one client. */
export function KycTab({ clientId, editable }: { clientId: string; editable: boolean }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const key = ["client", clientId, "kyc"];
  const url = `/clients/${clientId}/kyc`;
  const q = useQuery({ queryKey: key, queryFn: () => api.get<Checklist>(url) });
  const [item, setItem] = useState<Item | null>(null);
  const [adding, setAdding] = useState(false);
  const docs = useQuery({ queryKey: ["documents", clientId, "kyc-picker"], queryFn: () => api.get<Page<DocumentItem>>(`/clients/${clientId}/documents?size=100`), enabled: !!item });
  const canEdit = editable && (can("DOCUMENT_UPLOAD") || can("DOCUMENT_REVIEW"));
  const done = (c: Checklist) => queryClient.setQueryData(key, c);

  const save = async (v: Record<string, string>, files: Record<string, File | undefined>) => {
    let documentId = v.documentId || null;
    if (files.file) {
      const fd = new FormData();
      fd.append("file", files.file);
      // A new file for a paper that already has one becomes its next version, so the old one stays on record.
      if (item!.documentId) documentId = (await api.post<DocumentItem>(`/documents/${item!.documentId}/versions`, fd)).id;
      else { fd.append("clientId", clientId); fd.append("documentType", "KYC"); documentId = (await api.post<DocumentItem>("/documents/upload", fd)).id; }
      await queryClient.invalidateQueries({ queryKey: ["documents"] });
    }
    done(await api.put<Checklist>(`${url}/${item!.item}`, { status: v.status, documentId, note: v.note || null, expiresOn: v.expiresOn || null }));
  };

  if (q.isError) return <ErrorState error={q.error} onRetry={() => q.refetch()} />;
  if (!q.data) return <Skeleton className="h-60" />;
  return (
    <Card>
      <CardHeader title="Identity papers" description={`${q.data.done} of ${q.data.total} verified. A starting list for this kind of entity; add what else your firm asks for.`}
        actions={canEdit && can("DOCUMENT_UPLOAD") && <Button size="sm" variant="secondary" onClick={() => setAdding(true)}><Plus className="h-4 w-4" /> Add a paper</Button>} />
      <Table>
        <thead><tr><Th>Paper</Th><Th>Status</Th><Th>File</Th><Th>Valid until</Th><Th>Last change</Th><Th /></tr></thead>
        <tbody>{q.data.items.map((i) => (
          <tr key={i.item}>
            <Td><p className="font-medium">{i.label}</p>{i.help && <p className="max-w-sm text-xs text-muted">{i.help}</p>}{i.note && <p className="text-xs text-muted italic">“{i.note}”</p>}</Td>
            <Td>{i.expired ? <Badge tone="danger">Expired</Badge> : <Badge tone={STATUS[i.status][0]}>{STATUS[i.status][1]}</Badge>}</Td>
            <Td>{i.documentId ? <button type="button" className="max-w-48 truncate text-left text-primary hover:underline" onClick={() => attempt(() => downloadFile(`/documents/${i.documentId}/download`, i.documentName ?? "document"))}>{i.documentName}</button> : "—"}</Td>
            <Td>{i.expiresOn ? <>{formatDate(i.expiresOn)}{!i.expired && i.daysToExpiry <= 30 && <p className="text-xs text-danger">{i.daysToExpiry === 0 ? "Today" : `In ${i.daysToExpiry} day${i.daysToExpiry === 1 ? "" : "s"}`}</p>}</> : "—"}</Td>
            <Td>{i.updatedBy ? <>{i.verifiedBy ?? i.updatedBy}<p className="text-xs text-muted">{formatDateTime(i.verifiedAt ?? i.updatedAt)}</p></> : "—"}</Td>
            <Td className="text-right whitespace-nowrap">{canEdit && <>
              <Button size="sm" variant="secondary" onClick={() => setItem(i)}>Update</Button>
              {i.own && i.status === "PENDING" && <Button size="icon" variant="ghost" aria-label={`Remove ${i.label}`} onClick={() => attempt(async () => done(await api.del<Checklist>(`${url}/${i.item}`)))}><Trash2 className="h-4 w-4" /></Button>}
            </>}</Td>
          </tr>))}</tbody>
      </Table>
      {adding && <FormDialog title="Add a paper to this client's list" submitLabel="Add" fields={[{ name: "label", label: "Name of the paper", required: true, max: 150 }]} onClose={() => setAdding(false)} onSubmit={async (v) => done(await api.post<Checklist>(url, v))} />}
      {item && docs.data && <FormDialog title={item.label} description={item.help ?? undefined} onClose={() => setItem(null)} onSubmit={save}
        initial={{ status: item.status === "PENDING" ? "RECEIVED" : item.status, documentId: item.documentId ?? "", note: item.note ?? "", expiresOn: item.expiresOn ?? "" }}
        fields={[
          { name: "status", label: "Status", type: "select", required: true, options: (["PENDING", "RECEIVED", ...(can("DOCUMENT_REVIEW") ? ["VERIFIED"] : []), "NOT_APPLICABLE"] as Status[]).map((s) => ({ value: s, label: STATUS[s][1] })) },
          { name: "documentId", label: "Stored document", type: "select", options: docs.data.items.filter((d) => d.status !== "REJECTED" && d.status !== "ARCHIVED").map((d) => ({ value: d.id, label: d.originalFilename })), when: (v) => v.status === "RECEIVED" || v.status === "VERIFIED" },
          ...(can("DOCUMENT_UPLOAD") ? [{ name: "file", label: item.documentId ? "Or upload a newer copy" : "Or upload it now", type: "file" as const, accept: ".pdf,.png,.jpg,.jpeg", when: (v: Record<string, string>) => v.status === "RECEIVED" }] : []),
          { name: "expiresOn", label: "Valid until", type: "date", hint: "Leave blank if it does not expire", when: (v) => v.status === "RECEIVED" || v.status === "VERIFIED" },
          { name: "note", label: "Note", type: "textarea", max: 500, full: true, hint: "Say why, if the paper is not needed" },
        ]} />}
    </Card>
  );
}
