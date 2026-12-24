import { useQuery, useQueryClient } from "@tanstack/react-query";
import { FileDown } from "lucide-react";
import { useState } from "react";
import { DetailList } from "@/components/common";
import { FormDialog, attempt, blankToNull } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader } from "@/components/ui";
import { api, downloadFile, qs } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatDate } from "@/lib/utils";

type Portal = { einvoiceExpected: boolean; ewayExpected: boolean; problems: string[]; notes: string[]; irn: string | null; ackNo: string | null; ackDate: string | null; ewayBillNo: string | null; ewayValidUntil: string | null };

/** E-invoice and e-way bill files for the government portals, and the numbers they return. */
export function PortalCard({ invoiceId }: { invoiceId: string }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const [dialog, setDialog] = useState<"refs" | "eway" | null>(null);
  const key = ["accounting", "invoice", invoiceId, "portal"];
  const q = useQuery({ queryKey: key, queryFn: () => api.get<Portal>(`/invoices/${invoiceId}/portal`), enabled: can("TAX_READ") });
  if (!q.data) return null;
  const p = q.data, blocked = p.problems.length > 0;
  return (
    <Card className="mt-5">
      <CardHeader title="E-invoice and e-way bill" description="Upload the file on the government portal, then record the numbers it gives."
        actions={<div className="flex flex-wrap gap-2"><Button size="sm" variant="secondary" disabled={blocked} onClick={() => attempt(() => downloadFile(`/invoices/${invoiceId}/portal/file?kind=EINVOICE`, "einvoice.json"))}><FileDown className="h-4 w-4" /> E-invoice file</Button>
          <Button size="sm" variant="secondary" disabled={blocked} onClick={() => setDialog("eway")}><FileDown className="h-4 w-4" /> E-way bill file</Button>{can("TAX_WRITE") && <Button size="sm" onClick={() => setDialog("refs")}>Record numbers</Button>}</div>} />
      <div className="space-y-3 p-5">
        <div className="flex flex-wrap gap-2">{p.einvoiceExpected && !p.irn && <Badge tone="warning">E-invoice needed</Badge>}{p.ewayExpected && !p.ewayBillNo && <Badge tone="warning">E-way bill may be needed</Badge>}</div>
        {p.problems.map((x) => <p key={x} className="text-sm text-danger">{x}</p>)}{p.notes.map((x) => <p key={x} className="text-sm text-muted">{x}</p>)}
        {(p.irn || p.ewayBillNo) && <DetailList items={[{ label: "IRN", value: p.irn && <span className="font-mono text-xs break-all">{p.irn}</span> }, { label: "Acknowledgement", value: p.ackNo && `${p.ackNo} · ${formatDate(p.ackDate)}` }, { label: "E-way bill", value: p.ewayBillNo && `${p.ewayBillNo} · valid until ${formatDate(p.ewayValidUntil)}` }]} />}
      </div>
      {dialog === "refs" && <FormDialog title="Record portal numbers" onClose={() => setDialog(null)} initial={{ irn: p.irn ?? "", ackNo: p.ackNo ?? "", ackDate: p.ackDate ?? "", ewayBillNo: p.ewayBillNo ?? "", ewayValidUntil: p.ewayValidUntil ?? "" }} fields={[{ name: "irn", label: "IRN", max: 64, full: true, hint: "64 characters" }, { name: "ackNo", label: "Acknowledgement number", max: 30 }, { name: "ackDate", label: "Acknowledgement date", type: "date" }, { name: "ewayBillNo", label: "E-way bill number", max: 12, hint: "12 digits" }, { name: "ewayValidUntil", label: "Valid until", type: "date" }]}
        onSubmit={async (v) => { queryClient.setQueryData(key, await api.put<Portal>(`/invoices/${invoiceId}/portal`, blankToNull(v))); }} />}
      {dialog === "eway" && <FormDialog title="E-way bill file" submitLabel="Download" onClose={() => setDialog(null)} fields={[{ name: "vehicleNo", label: "Vehicle number" }, { name: "transporterId", label: "Transporter's GSTIN" }, { name: "distanceKm", label: "Distance (km)", type: "number", required: true }]} onSubmit={(v) => downloadFile(`/invoices/${invoiceId}/portal/file${qs({ kind: "EWAY", ...v })}`, "ewaybill.json")} />}
    </Card>
  );
}
