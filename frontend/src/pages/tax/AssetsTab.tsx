import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Plus, Trash2 } from "lucide-react";
import { useState } from "react";
import { EmptyState, ErrorState, LoadingRows } from "@/components/common";
import { FormDialog, attempt, blankToNull } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Table, Td, Th } from "@/components/ui";
import { api, qs } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatINR } from "@/lib/money";
import { taxYearOf, todayIso, yearLabel } from "@/lib/periods";
import { formatDate } from "@/lib/utils";
import { YearSelect } from "./common";

type Asset = { id: string; name: string; block: string; cost: string; acquiredOn: string; putToUseOn: string; usefulLifeYears: string | null; disposedOn: string | null; disposalValue: string | null };
const BLOCKS = [["BUILDING_RESIDENTIAL", "Residential buildings"], ["BUILDING", "Other buildings"], ["FURNITURE", "Furniture and fittings"], ["PLANT", "Plant, machinery, office equipment"], ["VEHICLE", "Motor cars (own use)"], ["VEHICLE_HIRE", "Vehicles used for hire"], ["COMPUTER", "Computers and software"], ["INTANGIBLE", "Intangible assets"]].map(([value, label]) => ({ value, label }));
const blockName = (b: string) => BLOCKS.find((x) => x.value === b)?.label ?? b;

export function AssetsTab({ clientId }: { clientId: string }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const [year, setYear] = useState(taxYearOf(todayIso()));
  const [dialog, setDialog] = useState<"add" | "openings" | Asset | null>(null);
  const list = useQuery({ queryKey: ["assets", clientId], queryFn: () => api.get<Asset[]>(`/assets?clientId=${clientId}`) });
  const openings = useQuery({ queryKey: ["assets", clientId, "openings", year], queryFn: () => api.get<Record<string, string>>(`/assets/openings${qs({ clientId, startYear: year })}`) });
  const refresh = () => queryClient.invalidateQueries({ queryKey: ["assets", clientId] });
  const write = can("TAX_WRITE");
  return (
    <div className="space-y-5">
      <Card>
        <CardHeader title="Asset register" description="Both depreciation methods and the depreciation journal come from this list. Prepare the “Depreciation schedule” in Returns." actions={write && <Button size="sm" onClick={() => setDialog("add")}><Plus className="h-4 w-4" /> Add asset</Button>} />
        {list.isError ? <ErrorState error={list.error} onRetry={() => list.refetch()} /> : (
          <Table>
            <thead><tr><Th>Asset</Th><Th>Tax block</Th><Th className="text-right">Cost</Th><Th>Bought</Th><Th>Put to use</Th><Th className="text-right">Useful life</Th><Th>Status</Th><Th /></tr></thead>
            <tbody>{list.isPending ? <LoadingRows cols={8} /> : list.data.map((a) => <tr key={a.id}><Td className="font-medium">{a.name}</Td><Td>{blockName(a.block)}</Td><Td className="text-right font-mono">{formatINR(a.cost)}</Td><Td>{formatDate(a.acquiredOn)}</Td><Td>{formatDate(a.putToUseOn)}</Td><Td className="text-right">{a.usefulLifeYears ? `${a.usefulLifeYears} years` : "—"}</Td>
              <Td>{a.disposedOn ? <><Badge>Sold</Badge><p className="text-xs text-muted">{formatDate(a.disposedOn)} · ₹{formatINR(a.disposalValue)}</p></> : <Badge tone="success">In use</Badge>}</Td>
              <Td className="text-right whitespace-nowrap">{write && !a.disposedOn && <><Button size="sm" variant="ghost" onClick={() => setDialog(a)}>Sell</Button><Button size="icon" variant="ghost" aria-label={`Delete ${a.name}`} onClick={async () => { if (await attempt(() => api.del(`/assets/${a.id}`), "Asset removed")) refresh(); }}><Trash2 className="h-4 w-4" /></Button></>}</Td></tr>)}</tbody>
          </Table>
        )}
        {list.data?.length === 0 && <EmptyState title="No assets yet" />}
      </Card>
      <Card>
        <CardHeader title="Opening tax values" description="Written-down value of each block at the start of the year, from last year's return." actions={<div className="flex items-end gap-2"><YearSelect value={year} onChange={setYear} />{write && <Button variant="secondary" disabled={!openings.data} onClick={() => setDialog("openings")}>Edit</Button>}</div>} />
        <dl className="grid gap-3 p-5 sm:grid-cols-2 lg:grid-cols-4">{Object.entries(openings.data ?? {}).map(([b, v]) => <div key={b}><dt className="text-xs text-muted">{blockName(b)}</dt><dd className="font-mono">{formatINR(v)}</dd></div>)}</dl>
        {openings.data && !Object.keys(openings.data).length && <p className="px-5 pb-6 text-sm text-muted">None for {yearLabel(year)}.</p>}
      </Card>
      {dialog === "add" && <FormDialog title="Add asset" onClose={() => setDialog(null)} fields={[{ name: "name", label: "Asset", required: true, max: 200 }, { name: "block", label: "Tax block", type: "select", required: true, options: BLOCKS }, { name: "cost", label: "Cost without GST credit (₹)", type: "amount", required: true }, { name: "usefulLifeYears", label: "Useful life in years", hint: "Companies Act. Blank skips book depreciation" }, { name: "acquiredOn", label: "Bought on", type: "date", required: true }, { name: "putToUseOn", label: "Put to use on", type: "date", required: true }]}
        onSubmit={async (v) => { await api.post("/assets", { ...blankToNull(v), clientId }); await refresh(); }} />}
      {dialog === "openings" && <FormDialog title={`Opening tax values, ${yearLabel(year)}`} onClose={() => setDialog(null)} initial={openings.data} fields={BLOCKS.map((b) => ({ name: b.value, label: b.label, type: "amount" as const }))}
        onSubmit={async (v) => { await api.put("/assets/openings", { clientId, startYear: year, blocks: Object.fromEntries(Object.entries(v).map(([k, x]) => [k, x || "0"])) }); await refresh(); }} />}
      {dialog && typeof dialog === "object" && <FormDialog title={`Sell ${dialog.name}`} submitLabel="Record sale" onClose={() => setDialog(null)} fields={[{ name: "disposedOn", label: "Sold on", type: "date", required: true }, { name: "disposalValue", label: "Sale value (₹)", type: "amount", required: true }]}
        onSubmit={async (v) => { await api.post(`/assets/${dialog.id}/dispose`, v); await refresh(); }} />}
    </div>
  );
}
