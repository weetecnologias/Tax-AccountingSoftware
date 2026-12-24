import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Building2, Megaphone, Plus } from "lucide-react";
import { useState } from "react";
import { toast } from "sonner";
import { attempt, FormDialog, blankToNull, type FormField } from "@/components/form-dialog";
import { ConfirmDialog, ErrorState, LoadingRows, PageHeader, StatusBadge } from "@/components/common";
import { Badge, Button, Card, CardHeader, Table, Td, Th } from "@/components/ui";
import { api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatDate } from "@/lib/utils";

type Firm = {
  id: string; name: string; status: "ACTIVE" | "SUSPENDED"; platform: boolean; contactEmail: string; contactPhone: string | null; maxUsers: number; maxClients: number;
  activeUsers: number; clients: number; lastLoginAt: string | null; suspendedReason: string | null; createdAt: string;
};
const DETAILS: FormField[] = [
  { name: "name", label: "Firm name", required: true, max: 200 },
  { name: "contactEmail", label: "Contact email", type: "email", required: true },
  { name: "contactPhone", label: "Contact phone", max: 20 },
  { name: "maxUsers", label: "Staff logins allowed", type: "number", required: true, hint: "Client portal logins are not counted" },
  { name: "maxClients", label: "Clients allowed", type: "number", required: true },
];
const PASSWORD_HINT = "12+ characters with upper-case, lower-case and a digit. It must be changed at first sign-in.";

/** Platform administration: every CA firm, its limits and its access. Firms' client data is not visible here. */
export function FirmsPage() {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const keys = useQuery({ queryKey: ["platform-keys"], queryFn: () => api.get<{ currentKeyVersion: number; readableKeyVersions: number[]; valuesOnOldKeys: number; finished: boolean }>("/platform/keys"), enabled: can("PLATFORM_KEYS") });
  const firms = useQuery({ queryKey: ["firms"], queryFn: () => api.get<Firm[]>("/platform/firms") });
  const [dialog, setDialog] = useState<{ kind: "new" | "edit" | "suspend" | "reactivate" | "reset" | "broadcast"; firm?: Firm } | null>(null);
  const refresh = () => queryClient.invalidateQueries({ queryKey: ["firms"] });
  const close = () => setDialog(null);
  const f = dialog?.firm;
  const body = (v: Record<string, string>) => ({ ...blankToNull(v), maxUsers: Number(v.maxUsers), maxClients: Number(v.maxClients) });

  return (
    <div>
      <PageHeader title="CA firms" description="Each firm signs in with its own logins and sees only its own clients."
        actions={<>
          {can("PLATFORM_BROADCAST") && <Button variant="secondary" onClick={() => setDialog({ kind: "broadcast" })}><Megaphone className="h-4 w-4" /> Message all firms</Button>}
          <Button onClick={() => setDialog({ kind: "new" })}><Plus className="h-4 w-4" /> New firm</Button>
        </>} />
      <Card>
        {firms.isError ? <ErrorState error={firms.error} onRetry={() => firms.refetch()} /> : (
          <Table>
            <thead><tr><Th>Firm</Th><Th>Status</Th><Th className="text-right">Staff</Th><Th className="text-right">Clients</Th><Th>Last sign-in</Th><Th /></tr></thead>
            <tbody>
              {firms.isPending ? <LoadingRows cols={6} /> : firms.data.map((x) => (
                <tr key={x.id}>
                  <Td><p className="flex items-center gap-2 font-medium"><Building2 className="h-4 w-4 text-emerald" aria-hidden />{x.name}{x.platform && <Badge tone="info">Platform</Badge>}</p><p className="text-xs text-muted">{x.contactEmail}</p></Td>
                  <Td><StatusBadge status={x.status} />{x.suspendedReason && <p className="mt-1 max-w-48 text-xs text-muted">{x.suspendedReason}</p>}</Td>
                  <Td className="text-right tabular-nums">{x.activeUsers} / {x.maxUsers}</Td>
                  <Td className="text-right tabular-nums">{x.clients} / {x.maxClients}</Td>
                  <Td className="whitespace-nowrap text-muted">{formatDate(x.lastLoginAt)}</Td>
                  <Td className="space-x-1 text-right whitespace-nowrap">
                    <Button size="sm" variant="ghost" onClick={() => setDialog({ kind: "edit", firm: x })}>Edit</Button>
                    {!x.platform && <>
                      <Button size="sm" variant="ghost" onClick={() => setDialog({ kind: "reset", firm: x })}>Reset password</Button>
                      {x.status === "ACTIVE" ? <Button size="sm" variant="ghost" className="text-danger" onClick={() => setDialog({ kind: "suspend", firm: x })}>Suspend</Button>
                        : <Button size="sm" variant="ghost" onClick={() => setDialog({ kind: "reactivate", firm: x })}>Reactivate</Button>}
                    </>}
                  </Td>
                </tr>
              ))}
            </tbody>
          </Table>
        )}
      </Card>
      {keys.data && <Card className="mt-5"><CardHeader title="Encryption key" description="Protects PANs, bank numbers, sign-in secrets and stored files. After the server gets a new key, re-encrypt, then remove the old key from the server." />
        <div className="flex flex-wrap items-center justify-between gap-3 p-5 text-sm"><span>Key {keys.data.currentKeyVersion} is in use. {keys.data.valuesOnOldKeys ? `${keys.data.valuesOnOldKeys} values still use an older key.` : keys.data.finished ? "Nothing stored uses an older key." : "Stored files may still use an older key. Run Re-encrypt to the end before you remove it."}</span>
          <Button variant="secondary" disabled={keys.data.readableKeyVersions.length < 2} title={keys.data.readableKeyVersions.length < 2 ? "Only one key is configured, so there is nothing to change over" : undefined}
            onClick={() => attempt(() => api.post("/platform/keys/re-encrypt"), "Started. Follow it under Settings → Background work.")}>Re-encrypt with key {keys.data.currentKeyVersion}</Button></div></Card>}

      {dialog?.kind === "new" && (
        <FormDialog title="New CA firm" description="Creates the firm and its first administrator, who then adds staff and clients." submitLabel="Create firm" initial={{ maxUsers: "10", maxClients: "100" }} onClose={close}
          fields={[...DETAILS, { name: "adminName", label: "Administrator's name", required: true, max: 200 }, { name: "adminEmail", label: "Administrator's sign-in email", type: "email", required: true },
            { name: "adminTemporaryPassword", label: "Temporary password", type: "password", required: true, hint: PASSWORD_HINT }]}
          onSubmit={async (v) => { await api.post("/platform/firms", body(v)); await refresh(); toast.success("Firm created. Share the temporary password securely."); }} />
      )}
      {dialog?.kind === "edit" && f && (
        <FormDialog title={`Edit ${f.name}`} fields={DETAILS} onClose={close}
          initial={{ name: f.name, contactEmail: f.contactEmail, contactPhone: f.contactPhone ?? "", maxUsers: String(f.maxUsers), maxClients: String(f.maxClients) }}
          onSubmit={async (v) => { await api.put(`/platform/firms/${f.id}`, body(v)); await refresh(); }} />
      )}
      {dialog?.kind === "reset" && f && (
        <FormDialog title={`Reset a password at ${f.name}`} description="For an administrator of the firm who cannot sign in. All of their sessions end." submitLabel="Reset password" tone="danger" onClose={close}
          fields={[{ name: "email", label: "Administrator's sign-in email", type: "email", required: true }, { name: "temporaryPassword", label: "Temporary password", type: "password", required: true, hint: PASSWORD_HINT }]}
          onSubmit={(v) => api.post(`/platform/firms/${f.id}/reset-admin-password`, v)} />
      )}
      {dialog?.kind === "broadcast" && (
        <FormDialog title="Message all firms" description="Appears in the notifications of every staff user of every firm." submitLabel="Send" onClose={close} initial={{ severity: "INFO" }}
          fields={[{ name: "title", label: "Title", required: true, max: 200 }, { name: "body", label: "Message", type: "textarea", max: 1000, required: true },
            { name: "severity", label: "Importance", type: "select", required: true, options: [{ value: "INFO", label: "Information" }, { value: "WARNING", label: "Important" }, { value: "URGENT", label: "Urgent" }] }]}
          onSubmit={async (v) => { await api.post("/platform/broadcast", v); toast.success("Message sent"); }} />
      )}
      {dialog?.kind === "suspend" && f && (
        <ConfirmDialog open onOpenChange={(o) => !o && close()} title={`Suspend ${f.name}`} description="Everyone at this firm is signed out at once and cannot sign in. No data is deleted." confirmLabel="Suspend firm" tone="danger"
          commentLabel="Reason" commentRequired onConfirm={async (reason) => { await api.post(`/platform/firms/${f.id}/suspend`, { reason }); await refresh(); }} />
      )}
      {dialog?.kind === "reactivate" && f && (
        <ConfirmDialog open onOpenChange={(o) => !o && close()} title={`Reactivate ${f.name}`} description="Its users can sign in again." confirmLabel="Reactivate" tone="success"
          onConfirm={async () => { await api.post(`/platform/firms/${f.id}/reactivate`); await refresh(); }} />
      )}
    </div>
  );
}
