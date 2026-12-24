import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus } from "lucide-react";
import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { toast } from "sonner";
import { EmptyState, ErrorState, LoadingRows } from "@/components/common";
import { FormDialog, blankToNull, type FormField } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Field, Input, Table, Td, Th } from "@/components/ui";
import { api, qs } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatINR } from "@/lib/money";
import { todayIso } from "@/lib/periods";
import type { GstRate } from "@/types/accounting";

export type Item = { id: string; code: string; name: string; kind: "GOODS" | "SERVICE"; unit: string; hsnSac: string; gstRate: string; salePrice: string | null; purchasePrice: string | null; openingQty: string | null; openingValue: string | null; reorderLevel: string | null; active: boolean; version: number; rateValid: boolean };
type Stock = { lines: { itemId: string; code: string; name: string; unit: string; opening: string; in: string; out: string; adjusted: string; closing: string; averageCost: string; value: string; low: boolean; negative: boolean }[]; totalValue: string; bookValue: string; difference: string };
export const useItems = (clientId: string) => useQuery({ queryKey: ["accounting", clientId, "items"], queryFn: () => api.get<Item[]>(`/items?clientId=${clientId}`) });

export function ItemsTab({ clientId, active }: { clientId: string; active: boolean }) {
  const { can } = useAuth();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [asOf, setAsOf] = useState(todayIso());
  const [dialog, setDialog] = useState<"new" | "rate" | { edit: Item } | { adjust: { id: string; name: string } } | null>(null);
  const items = useItems(clientId);
  const stock = useQuery({ queryKey: ["accounting", clientId, "stock", asOf], queryFn: () => api.get<Stock>(`/items/stock${qs({ clientId, asOf })}`), enabled: !!asOf });
  const rates = useQuery({ queryKey: ["gst-rates", todayIso()], queryFn: () => api.get<GstRate[]>(`/invoices/gst-rates?date=${todayIso()}`) });
  const refresh = () => queryClient.invalidateQueries({ queryKey: ["accounting", clientId] });
  const write = can("ACCOUNTING_WRITE") && active;
  const rateOptions = (rates.data ?? []).map((r) => ({ value: String(Number(r.rate)), label: `${Number(r.rate)}%` }));
  const fields: FormField[] = [{ name: "code", label: "Code", required: true, max: 40 }, { name: "name", label: "Name", required: true, max: 200 }, { name: "kind", label: "Kind", type: "select", required: true, options: [{ value: "GOODS", label: "Goods (stock is kept)" }, { value: "SERVICE", label: "Service" }] }, { name: "unit", label: "Unit", required: true, max: 10, hint: "e.g. NOS, KGS, MTR" },
    { name: "hsnSac", label: "HSN or SAC", required: true, max: 8 }, { name: "gstRate", label: "GST rate", type: "select", required: true, options: rateOptions }, { name: "salePrice", label: "Selling price (₹)", type: "amount" }, { name: "purchasePrice", label: "Purchase price (₹)", type: "amount" },
    { name: "openingQty", label: "Opening quantity", when: (v) => v.kind === "GOODS" }, { name: "openingValue", label: "Opening value (₹)", type: "amount", when: (v) => v.kind === "GOODS" }, { name: "reorderLevel", label: "Warn when stock falls to", when: (v) => v.kind === "GOODS" }, { name: "active", label: "In use", type: "checkbox" }];
  const body = (v: Record<string, string>) => ({ ...blankToNull(v), active: v.active === "true", clientId });
  const s = stock.data;
  return (
    <div className="space-y-5">
      <Card>
        <CardHeader title="Items" description="Choose an item on an invoice to fill its HSN, rate and price, and to move its stock." actions={write && <><Button size="sm" variant="secondary" onClick={() => setDialog("rate")}>Change a GST rate</Button><Button size="sm" onClick={() => setDialog("new")}><Plus className="h-4 w-4" /> New item</Button></>} />
        {items.isError ? <ErrorState error={items.error} /> : <Table>
          <thead><tr><Th>Item</Th><Th>HSN/SAC</Th><Th className="text-right">GST</Th><Th className="text-right">Selling price</Th><Th className="text-right">Purchase price</Th><Th /></tr></thead>
          <tbody>{items.isPending ? <LoadingRows cols={6} /> : items.data.map((i) => <tr key={i.id}><Td><p className="font-medium">{i.name} {!i.active && <Badge>Not in use</Badge>}</p><p className="font-mono text-xs text-muted">{i.code} · {i.unit}</p></Td><Td className="font-mono">{i.hsnSac}</Td><Td className="text-right">{Number(i.gstRate)}%{!i.rateValid && <Badge tone="danger" className="ml-1">No longer valid</Badge>}</Td><Td className="text-right font-mono">{i.salePrice ? formatINR(i.salePrice) : "—"}</Td><Td className="text-right font-mono">{i.purchasePrice ? formatINR(i.purchasePrice) : "—"}</Td>
            <Td className="text-right">{write && <Button size="sm" variant="ghost" onClick={() => setDialog({ edit: i })}>Edit</Button>}</Td></tr>)}</tbody></Table>}
        {items.data?.length === 0 && <EmptyState title="No items yet" />}
      </Card>
      <Card>
        <CardHeader title="Stock" description="From posted invoices, valued at weighted average cost." actions={<div className="flex items-end gap-2"><Field label="As on" htmlFor="s-date"><Input id="s-date" type="date" value={asOf} onChange={(e) => setAsOf(e.target.value)} /></Field>
          {write && s && s.difference !== "0.00" && <Button variant="secondary" onClick={async () => { try { const r = await api.post<{ journalId: string }>("/items/closing-entry", { clientId, asOf }); await refresh(); navigate(`/accounting/journals/${r.journalId}`); } catch (e) { toast.error(e instanceof Error ? e.message : "Failed"); } }}>Draft closing entry</Button>}</div>} />
        {stock.isError ? <ErrorState error={stock.error} /> : <Table>
          <thead><tr><Th>Item</Th><Th className="text-right">Opening</Th><Th className="text-right">In</Th><Th className="text-right">Out</Th><Th className="text-right">Adjusted</Th><Th className="text-right">Closing</Th><Th className="text-right">Average cost</Th><Th className="text-right">Value</Th><Th /></tr></thead>
          <tbody>{!s ? <LoadingRows cols={9} /> : s.lines.map((l) => <tr key={l.itemId}><Td>{l.name}{l.low && <Badge tone="warning" className="ml-1.5">Low</Badge>}{l.negative && <Badge tone="danger" className="ml-1.5">Below zero</Badge>}</Td>{[l.opening, l.in, l.out, l.adjusted, l.closing].map((x, n) => <Td key={n} className="text-right font-mono">{x}</Td>)}<Td className="text-right font-mono">{formatINR(l.averageCost)}</Td><Td className="text-right font-mono">{formatINR(l.value)}</Td>
            <Td className="text-right">{write && <Button size="sm" variant="ghost" onClick={() => setDialog({ adjust: { id: l.itemId, name: l.name } })}>Adjust</Button>}</Td></tr>)}</tbody></Table>}
        {s && <p className="px-5 py-3 text-sm">Stock value <b className="font-mono">₹{formatINR(s.totalValue)}</b> · in the books <b className="font-mono">₹{formatINR(s.bookValue)}</b>{s.difference !== "0.00" && <span className="text-[#8a5a12]"> · difference ₹{formatINR(s.difference)}</span>}</p>}
      </Card>
      {(dialog === "new" || (dialog && typeof dialog === "object" && "edit" in dialog)) && (() => { const e = dialog === "new" ? null : (dialog as { edit: Item }).edit; return (
        <FormDialog title={e ? `Edit ${e.name}` : "New item"} fields={fields} onClose={() => setDialog(null)} initial={e ? Object.fromEntries(Object.entries({ ...e, gstRate: String(Number(e.gstRate)) }).map(([k, v]) => [k, v === null ? "" : String(v)])) : { kind: "GOODS", unit: "NOS", active: "true" }}
          onSubmit={async (v) => { if (e) await api.put(`/items/${e.id}`, { ...body(v), version: e.version }); else await api.post("/items", body(v)); await refresh(); }} />); })()}
      {dialog === "rate" && <FormDialog title="Change a GST rate" description="When the law changes the rate of some goods, update every item with that HSN at once. Old invoices keep their rate." submitLabel="Change items" onClose={() => setDialog(null)} fields={[{ name: "hsnPrefix", label: "HSN starts with", required: true, max: 8 }, { name: "fromRate", label: "Only items now at", type: "select", options: ["0", "5", "12", "18", "28", "40"].map((x) => ({ value: x, label: `${x}%` })) }, { name: "toRate", label: "New rate", type: "select", required: true, options: rateOptions }]}
        onSubmit={async (v) => { const r = await api.post<{ changed: number }>("/items/rate-change", { ...blankToNull(v), clientId }); await refresh(); toast.success(`${r.changed} item(s) changed`); }} />}
      {dialog && typeof dialog === "object" && "adjust" in dialog && <FormDialog title={`Adjust ${dialog.adjust.name}`} description="For damage, theft or a count that differs." onClose={() => setDialog(null)} initial={{ adjustedOn: asOf }} fields={[{ name: "adjustedOn", label: "Date", type: "date", required: true }, { name: "quantity", label: "Quantity", required: true, hint: "Use a minus sign to reduce, e.g. -3" }, { name: "reason", label: "Reason", required: true, max: 300 }]}
        onSubmit={async (v) => { await api.post(`/items/${dialog.adjust.id}/adjustments`, v); await refresh(); }} />}
    </div>
  );
}
