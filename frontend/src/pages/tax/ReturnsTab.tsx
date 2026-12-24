import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import { EmptyState, ErrorState, LoadingRows, StatusBadge } from "@/components/common";
import { attempt } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Field, Select, Table, Td, Th } from "@/components/ui";
import { api, qs } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { latestEnded, periodsOf, taxYearOf, todayIso, yearLabel } from "@/lib/periods";
import { formatDate } from "@/lib/utils";
import { GstSteps } from "./GstSteps";
import { RegistrationSelect, TYPES, YearSelect, typeLabel, useRegistrations, type Filing } from "./common";

export function ReturnsTab({ clientId }: { clientId: string }) {
  const { can } = useAuth();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const regs = useRegistrations(clientId);
  const [params] = useSearchParams();
  const from = params.get("from"), to = params.get("to");
  const [year, setYear] = useState(taxYearOf(to ?? todayIso()));
  const [type, setType] = useState("GSTR9");
  const [size, setSize] = useState<"MONTH" | "QUARTER" | "">(from && to ? (from.slice(0, 7) === to.slice(0, 7) ? "MONTH" : "QUARTER") : "");
  const [end, setEnd] = useState("");
  const [gstEnd, setGstEnd] = useState(to ?? "");
  const [reg, setReg] = useState(params.get("reg") ?? "");
  const [busy, setBusy] = useState(false);
  const list = useQuery({ queryKey: ["returns", clientId, year], queryFn: () => api.get<Filing[]>(`/returns${qs({ clientId, from: `${year}-04-01`, to: `${year + 1}-03-31` })}`) });
  const meta = TYPES[type];
  const periods = periodsOf(meta.period, year);
  const period = periods.find((p) => p.end === end) ?? latestEnded(periods, todayIso());
  const active = (regs.data ?? []).filter((r) => r.status === "ACTIVE");
  const registration = active.find((r) => r.id === reg) ?? active[0], gstin = registration?.id ?? "";
  const files = size || (registration?.filingFrequency === "QUARTERLY" ? "QUARTER" : "MONTH"), gstPeriods = periodsOf(files, year);
  const gstPeriod = gstPeriods.find((p) => p.end === gstEnd) ?? latestEnded(gstPeriods, todayIso());

  const prepare = async () => {
    setBusy(true);
    await attempt(async () => {
      const f = await api.put<Filing>("/returns", { clientId, type, gstRegistrationId: meta.gst ? gstin : null, periodStart: period.start, periodEnd: period.end, inputs: {} });
      void queryClient.invalidateQueries({ queryKey: ["returns"] });
      navigate(`/returns/${f.id}`);
    });
    setBusy(false);
  };

  return (
    <div className="space-y-5">
      {registration && (
        <Card>
          <CardHeader title={`GST for ${gstPeriod.label}`} description="Follow the steps in order. Returns are calculated from the posted invoices; you check them." />
          <div className="flex flex-wrap items-end gap-3 border-b border-line p-5">
            <RegistrationSelect id="g-reg" regs={active} value={gstin} onChange={(v) => { setReg(v); setSize(""); setGstEnd(""); }} />
            <Field label="Files" htmlFor="g-size" className="w-32"><Select id="g-size" value={files} onChange={(e) => { setSize(e.target.value as "MONTH"); setGstEnd(""); }}><option value="MONTH">Monthly</option><option value="QUARTER">Quarterly</option></Select></Field>
            <YearSelect id="g-year" value={year} onChange={(y) => { setYear(y); setEnd(""); setGstEnd(""); }} />
            <Field label={files === "MONTH" ? "Month" : "Quarter"} htmlFor="g-period" className="w-44"><Select id="g-period" value={gstPeriod.end} onChange={(e) => setGstEnd(e.target.value)}>{gstPeriods.map((p) => <option key={p.end} value={p.end}>{p.label}</option>)}</Select></Field>
          </div>
          <GstSteps key={gstin + gstPeriod.start + gstPeriod.end} clientId={clientId} reg={gstin} period={gstPeriod} />
        </Card>
      )}
      {can("TAX_WRITE") && (
        <Card>
          <CardHeader title="Prepare another return" description="Calculates it from the books. You then check it, add anything the books do not hold, and send it for approval." />
          <div className="flex flex-wrap items-end gap-3 p-5">
            <Field label="Return" htmlFor="p-type" className="w-56"><Select id="p-type" value={type} onChange={(e) => { setType(e.target.value); setEnd(""); }}>{Object.entries(TYPES).filter(([k]) => k !== "GSTR1" && k !== "GSTR3B").map(([k, t]) => <option key={k} value={k}>{t.label}</option>)}</Select></Field>
            {meta.gst && (active.length ? <RegistrationSelect id="p-reg" regs={active} value={gstin} onChange={setReg} /> : <p className="pb-2 text-sm text-danger">The client has no active GSTIN.</p>)}
            <YearSelect id="p-year" value={year} onChange={(y) => { setYear(y); setEnd(""); setGstEnd(""); }} />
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
