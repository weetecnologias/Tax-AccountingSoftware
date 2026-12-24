import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { EmptyState, ErrorState, LoadingRows, StatusBadge } from "@/components/common";
import { attempt } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Field, Select, Table, Td, Th } from "@/components/ui";
import { api, qs } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { latestEnded, periodsOf, taxYearOf, todayIso, yearLabel } from "@/lib/periods";
import { formatDate } from "@/lib/utils";
import { RegistrationSelect, TYPES, YearSelect, typeLabel, useRegistrations, type Filing } from "./common";

export function ReturnsTab({ clientId }: { clientId: string }) {
  const { can } = useAuth();
  const navigate = useNavigate();
  const regs = useRegistrations(clientId);
  const [year, setYear] = useState(taxYearOf(todayIso()));
  const [type, setType] = useState("GSTR3B");
  const [size, setSize] = useState<"MONTH" | "QUARTER">("MONTH");
  const [end, setEnd] = useState("");
  const [reg, setReg] = useState("");
  const [busy, setBusy] = useState(false);
  const list = useQuery({ queryKey: ["returns", clientId, year], queryFn: () => api.get<Filing[]>(`/returns${qs({ clientId, from: `${year}-04-01`, to: `${year + 1}-03-31` })}`) });
  const meta = TYPES[type];
  const monthly = type === "GSTR1" || type === "GSTR3B";
  const periods = periodsOf(monthly ? size : meta.period, year);
  const period = periods.find((p) => p.end === end) ?? latestEnded(periods, todayIso());
  const active = (regs.data ?? []).filter((r) => r.status === "ACTIVE");
  const gstin = active.find((r) => r.id === reg)?.id ?? active[0]?.id ?? "";

  const prepare = async () => {
    setBusy(true);
    await attempt(async () => {
      const f = await api.put<Filing>("/returns", { clientId, type, gstRegistrationId: meta.gst ? gstin : null, periodStart: period.start, periodEnd: period.end, inputs: {} });
      navigate(`/returns/${f.id}`);
    });
    setBusy(false);
  };

  return (
    <div className="space-y-5">
      {can("TAX_WRITE") && (
        <Card>
          <CardHeader title="Prepare a return" description="Calculates it from the books. You then check it, add anything the books do not hold, and send it for approval." />
          <div className="flex flex-wrap items-end gap-3 p-5">
            <Field label="Return" htmlFor="p-type" className="w-56"><Select id="p-type" value={type} onChange={(e) => { setType(e.target.value); setEnd(""); }}>{Object.entries(TYPES).map(([k, t]) => <option key={k} value={k}>{t.label}</option>)}</Select></Field>
            {meta.gst && (active.length ? <RegistrationSelect id="p-reg" regs={active} value={gstin} onChange={setReg} /> : <p className="pb-2 text-sm text-danger">The client has no active GSTIN.</p>)}
            {monthly && <Field label="Files" htmlFor="p-size" className="w-32"><Select id="p-size" value={size} onChange={(e) => { setSize(e.target.value as "MONTH"); setEnd(""); }}><option value="MONTH">Monthly</option><option value="QUARTER">Quarterly</option></Select></Field>}
            <YearSelect id="p-year" value={year} onChange={(y) => { setYear(y); setEnd(""); }} />
            {periods.length > 1 && <Field label="Period" htmlFor="p-period" className="w-44"><Select id="p-period" value={period.end} onChange={(e) => setEnd(e.target.value)}>{periods.map((p) => <option key={p.end} value={p.end}>{p.label}</option>)}</Select></Field>}
            <Button loading={busy} disabled={meta.gst && !gstin} onClick={prepare}>Prepare</Button>
          </div>
        </Card>
      )}
      <Card>
        <CardHeader title={`Returns of ${yearLabel(year)}`} actions={!can("TAX_WRITE") && <YearSelect value={year} onChange={setYear} />} />
        {list.isError ? <ErrorState error={list.error} onRetry={() => list.refetch()} /> : (
          <Table>
            <thead><tr><Th>Return</Th><Th>Period</Th><Th>GSTIN</Th><Th>Status</Th><Th>Prepared by</Th><Th>Acknowledgement</Th></tr></thead>
            <tbody>{list.isPending ? <LoadingRows cols={6} /> : list.data.map((f) => (
              <tr key={f.id} className="cursor-pointer hover:bg-mint/40" onClick={() => navigate(`/returns/${f.id}`)}>
                <Td><button type="button" className="cursor-pointer font-medium hover:underline">{typeLabel(f.type)}</button>{f.revisionNo > 0 && <Badge className="ml-1.5">Revision {f.revisionNo}</Badge>}</Td>
                <Td className="whitespace-nowrap">{formatDate(f.periodStart)} – {formatDate(f.periodEnd)}</Td><Td className="font-mono text-xs">{f.gstin ?? "—"}</Td>
                <Td className="space-x-1"><StatusBadge status={f.status} />{f.booksChanged && <Badge tone="warning">Books changed</Badge>}{f.provisional && <Badge tone="warning">Provisional</Badge>}</Td>
                <Td className="text-muted">{f.preparedBy}</Td><Td>{f.referenceNo ? `${f.referenceNo} · ${formatDate(f.filedOn)}` : "—"}</Td>
              </tr>))}</tbody>
          </Table>
        )}
        {list.data?.length === 0 && <EmptyState title="No returns prepared for this year" />}
      </Card>
    </div>
  );
}
