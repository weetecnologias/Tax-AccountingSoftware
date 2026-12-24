import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Pencil, Plus } from "lucide-react";
import { useEffect, useState, type ReactNode } from "react";
import { toast } from "sonner";
import { EmptyState, ErrorState, LoadingRows } from "@/components/common";
import { FormDialog, attempt, blankToNull, type FormField, type Values } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Table, Td, Th } from "@/components/ui";
import { api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { formatINR } from "@/lib/money";
import { todayIso } from "@/lib/periods";
import { formatDate } from "@/lib/utils";
import { useParties } from "../accounting/PartiesTab";
import type { RuleSummary } from "../rules/TaxRulesPage";

type Employee = { id: string; name: string; panMasked: string | null; joinedOn: string | null; leftOn: string | null; monthlySalary: string; declared: Values; active: boolean; paidThisYear: string; deductedThisYear: string };
type Payee = { partyId: string; party: string; pan: string | null; statusCode: number; countryCode: number; country: string; oldRegime: boolean; residencyValidTo: string | null; form41Reference: string | null; foreignTaxId: string | null; address: string | null; email: string | null; phone: string | null };
type Deductor = { category: string; personName: string | null; designation: string | null; personPanMasked: string | null; phone: string | null; email: string | null };

const amount = (name: string, label: string, hint?: string, when?: FormField["when"]): FormField => ({ name, label, type: "amount", hint, when });
const old = (v: Values) => v.regime === "OLD";
/** Kept inside "declared": what the employee told the employer. */
const DECLARED: FormField[] = [
  { name: "regime", label: "Tax regime", type: "select", required: true, options: [{ value: "NEW", label: "New (default)" }, { value: "OLD", label: "Old, chosen by the employee" }] },
  { name: "age", label: "Age", type: "select", options: [{ value: "60", label: "60 to 79" }, { value: "80", label: "80 or more" }], hint: "Leave empty below 60", when: old },
  amount("salaryExpected", "Bonus and perquisites still to come", "This year, besides the monthly salary. Reduce it when they are paid"), amount("previousSalary", "Salary earlier this year", "From another employer, or paid before you started using TaxPilot"), amount("previousTds", "TDS on that salary"),
  amount("otherIncome", "Other income declared"), amount("employerNps", "Employer's NPS contribution"), amount("exemptAllowances", "Exempt allowances (HRA, LTA)", undefined, old), amount("professionalTax", "Professional tax for the year", undefined, old),
  amount("homeLoanInterest", "Home loan interest", undefined, old), amount("d80C", "80C investments", undefined, old), amount("d80CCD1B", "NPS, 80CCD(1B)", undefined, old), amount("d80D", "Health insurance, 80D", undefined, old), amount("otherDeductions", "Other deductions", undefined, old),
];
const EMPLOYEE: FormField[] = [
  { name: "name", label: "Name as on PAN", required: true, max: 75 }, { name: "pan", label: "PAN", max: 10, hint: "Without PAN, 20% is deducted once tax is due" }, { name: "joinedOn", label: "Joined on", type: "date" }, { name: "leftOn", label: "Last day", type: "date" },
  { ...amount("monthlySalary", "Monthly salary (₹)"), required: true }, ...DECLARED, { name: "active", label: "Active", type: "checkbox" },
];

export function EmployeesCard({ clientId }: { clientId: string }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const [editing, setEditing] = useState<Employee | "new" | null>(null);
  const [dialog, setDialog] = useState<"pay" | "run" | null>(null);
  const list = useQuery({ queryKey: ["withholding", clientId, "employees"], queryFn: () => api.get<Employee[]>(`/withholding/employees?clientId=${clientId}`) });
  const refresh = () => queryClient.invalidateQueries({ queryKey: ["withholding", clientId] });
  const active = (list.data ?? []).filter((e) => e.active), current = editing === "new" ? null : editing;
  return (
    <Card>
      <CardHeader title="Employees" description="TDS on salary is worked out from the estimated income of the whole year."
        actions={can("TAX_WRITE") && <div className="flex flex-wrap gap-2">{active.length > 0 && <><Button size="sm" onClick={() => setDialog("run")}>Record this month</Button><Button size="sm" variant="secondary" onClick={() => setDialog("pay")}>One payment</Button></>}
          <Button size="sm" variant="secondary" onClick={() => setEditing("new")}><Plus className="h-4 w-4" /> Employee</Button></div>} />
      {list.isError ? <ErrorState error={list.error} onRetry={() => list.refetch()} /> : list.data?.length === 0 ? <EmptyState title="No employees" description="Add employees to deduct tax on their salaries." /> : (
        <Table>
          <thead><tr><Th>Name</Th><Th>Regime</Th><Th className="text-right">Monthly salary</Th><Th className="text-right">Paid this year</Th><Th className="text-right">TDS this year</Th><Th /></tr></thead>
          <tbody>{list.isPending ? <LoadingRows cols={6} /> : list.data.map((e) => (
            <tr key={e.id}><Td><p className="font-medium">{e.name} {!e.active && <Badge>Inactive</Badge>}</p><p className="font-mono text-xs text-muted">{e.panMasked ?? <span className="text-danger">No PAN</span>}</p></Td><Td>{e.declared.regime === "OLD" ? "Old" : "New"}</Td>
              <Td className="text-right font-mono">{formatINR(e.monthlySalary)}</Td><Td className="text-right font-mono">{formatINR(e.paidThisYear)}</Td><Td className="text-right font-mono">{formatINR(e.deductedThisYear)}</Td>
              <Td className="text-right">{can("TAX_WRITE") && <Button size="icon" variant="ghost" aria-label={`Edit ${e.name}`} onClick={() => setEditing(e)}><Pencil className="h-4 w-4" /></Button>}</Td></tr>))}</tbody>
        </Table>
      )}
      {editing && <FormDialog title={current ? `Edit ${current.name}` : "Add an employee"} fields={EMPLOYEE.map((f) => (f.name === "pan" && current?.panMasked ? { ...f, hint: `Stored: ${current.panMasked}. Leave empty to keep it` } : f))} onClose={() => setEditing(null)}
        initial={current ? { ...current.declared, name: current.name, joinedOn: current.joinedOn ?? "", leftOn: current.leftOn ?? "", monthlySalary: current.monthlySalary, active: String(current.active) } : { regime: "NEW", active: "true" }}
        onSubmit={async (v) => {
          const { name, pan, joinedOn, leftOn, monthlySalary, active: on, ...declared } = v;
          const body = { clientId, ...blankToNull({ name, pan, joinedOn, leftOn, monthlySalary }), active: on === "true", declared: Object.fromEntries(Object.entries(declared).filter(([, x]) => x)) };
          await (current ? api.put(`/withholding/employees/${current.id}`, body) : api.post("/withholding/employees", body));
          await refresh();
        }} />}
      {dialog === "run" && <FormDialog title="Record this month's salaries" description="Records the usual monthly salary and its TDS for every active employee who has none this month. Book the salary expense to Salaries Payable separately." submitLabel="Record" initial={{ eventDate: todayIso() }} onClose={() => setDialog(null)}
        fields={[{ name: "eventDate", label: "Date of payment", type: "date", required: true }]}
        onSubmit={async (v) => { const r = await api.post<{ recorded: number; skipped: string[] }>("/withholding/salaries/run", { clientId, ...v }); await refresh(); toast.success(`${r.recorded} recorded${r.skipped.length ? `, ${r.skipped.length} left out` : ""}`, { description: r.skipped.join(". ") || undefined }); }} />}
      {dialog === "pay" && <FormDialog title="Record a salary payment" description="For a bonus, arrears or a different amount this month." submitLabel="Record" initial={{ eventDate: todayIso() }} onClose={() => setDialog(null)}
        fields={[{ name: "employeeId", label: "Employee", type: "select", required: true, options: active.map((e) => ({ value: e.id, label: e.name })) }, { name: "eventDate", label: "Date of payment", type: "date", required: true }, { ...amount("amount", "Gross amount (₹)"), required: true }]}
        onSubmit={async (v) => { await api.post("/withholding/salaries", v); await refresh(); toast.success("Recorded. Send its journal for approval."); }}>
        {(v) => <Live path="/withholding/salaries/preview" ready={!!v.employeeId} values={v} body={v}>{(d) => <>
          <p className="font-semibold">TDS ₹{formatINR(d.taxAmount)} ({d.rate}%) · pay ₹{formatINR(d.net)}</p>
          <p className="mt-0.5 text-xs text-muted">{d.reason}. Estimated income ₹{formatINR(d.estimatedIncome)}, tax for the year ₹{formatINR(d.yearTax)}, already deducted ₹{formatINR(d.alreadyDeducted)}.</p></>}</Live>}
      </FormDialog>}
    </Card>
  );
}

const STATUS = ["Company", "Individual", "Hindu undivided family", "Association of persons", "Association of companies only", "Co-operative society", "Firm", "Body of individuals", "Artificial juridical person", "Other"];

export function NonResidentsCard({ clientId }: { clientId: string }) {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const [editing, setEditing] = useState<Payee | "new" | null>(null);
  const [paying, setPaying] = useState(false);
  const list = useQuery({ queryKey: ["withholding", clientId, "non-residents"], queryFn: () => api.get<Payee[]>(`/withholding/non-residents?clientId=${clientId}`) });
  const countries = useQuery({ queryKey: ["countries"], queryFn: () => api.get<{ code: number; name: string }[]>("/withholding/countries"), staleTime: Infinity, enabled: !!editing });
  const rules = useQuery({ queryKey: ["tax-rules", "TDS", ""], queryFn: () => api.get<RuleSummary[]>("/tax-rules?category=TDS") });
  const parties = useParties(clientId);
  const refresh = () => queryClient.invalidateQueries({ queryKey: ["withholding", clientId] });
  const current = editing === "new" ? null : editing;
  return (
    <Card>
      <CardHeader title="Non-resident payees" description="The treaty rate is used only with a valid residency certificate and Form 41."
        actions={can("TAX_WRITE") && <div className="flex gap-2">{!!list.data?.length && <Button size="sm" onClick={() => setPaying(true)}>Record payment</Button>}<Button size="sm" variant="secondary" onClick={() => setEditing("new")}><Plus className="h-4 w-4" /> Payee</Button></div>} />
      {list.isError ? <ErrorState error={list.error} onRetry={() => list.refetch()} /> : list.data?.length === 0 ? <EmptyState title="No non-resident payees" description="Add the vendor under Books, Parties first, then its country and status here." /> : (
        <Table>
          <thead><tr><Th>Payee</Th><Th>Country</Th><Th>Residency certificate</Th><Th>Form 41</Th><Th /></tr></thead>
          <tbody>{list.isPending ? <LoadingRows cols={5} /> : list.data.map((p) => (
            <tr key={p.partyId}><Td><p className="font-medium">{p.party}</p><p className="font-mono text-xs text-muted">{p.pan ?? <span className="text-danger">No PAN</span>}</p></Td><Td>{p.country}<p className="text-xs text-muted">{STATUS[p.statusCode - 1]}</p></Td>
              <Td>{p.residencyValidTo ? <>until {formatDate(p.residencyValidTo)} {p.residencyValidTo < todayIso() && <Badge tone="warning">Expired</Badge>}</> : <Badge tone="warning">None</Badge>}</Td><Td>{p.form41Reference ?? <Badge tone="warning">None</Badge>}</Td>
              <Td className="text-right">{can("TAX_WRITE") && <Button size="icon" variant="ghost" aria-label={`Edit ${p.party}`} onClick={() => setEditing(p)}><Pencil className="h-4 w-4" /></Button>}</Td></tr>))}</tbody>
        </Table>
      )}
      {editing && (countries.data || current) && <FormDialog title={current ? `Edit ${current.party}` : "Add a non-resident payee"} onClose={() => setEditing(null)}
        initial={current ? { statusCode: String(current.statusCode), countryCode: String(current.countryCode), oldRegime: String(current.oldRegime), residencyValidTo: current.residencyValidTo ?? "", form41Reference: current.form41Reference ?? "", foreignTaxId: current.foreignTaxId ?? "", address: current.address ?? "", email: current.email ?? "", phone: current.phone ?? "" } : { statusCode: "1" }}
        fields={[...(current ? [] : [{ name: "partyId", label: "Vendor", type: "select", required: true, options: (parties.data ?? []).filter((p) => p.active && !list.data?.some((x) => x.partyId === p.id)).map((p) => ({ value: p.id, label: p.name })) } satisfies FormField]),
          { name: "statusCode", label: "Status", type: "select", required: true, options: STATUS.map((label, i) => ({ value: String(i + 1), label })) }, { name: "countryCode", label: "Country of residence", type: "select", required: true, options: (countries.data ?? []).map((c) => ({ value: String(c.code), label: c.name })) },
          { name: "residencyValidTo", label: "Residency certificate valid until", type: "date" }, { name: "form41Reference", label: "Form 41 acknowledgement", max: 40, hint: "Replaces Form 10F from 1 April 2026" }, { name: "foreignTaxId", label: "Foreign tax number", max: 25, hint: "This and the next three avoid the 20% rate when there is no PAN" },
          { name: "email", label: "Email", type: "email", max: 75 }, { name: "phone", label: "Phone with country code", max: 15 }, { name: "address", label: "Address abroad", max: 150, full: true }, { name: "oldRegime", label: "Has opted out of the new tax regime", type: "checkbox" }]}
        onSubmit={async ({ partyId, ...v }) => { await api.put(`/withholding/non-residents/${current?.partyId ?? partyId}`, { ...blankToNull(v), statusCode: Number(v.statusCode), countryCode: Number(v.countryCode), oldRegime: v.oldRegime === "true" }); await refresh(); }} />}
      {paying && <FormDialog title="Record a payment to a non-resident" submitLabel="Record" initial={{ eventDate: todayIso() }} onClose={() => setPaying(false)}
        fields={[{ name: "partyId", label: "Payee", type: "select", required: true, options: (list.data ?? []).map((p) => ({ value: p.partyId, label: p.party })) },
          { name: "ruleCode", label: "Nature of income", type: "select", required: true, options: (rules.data ?? []).filter((r) => r.code.startsWith("TDS.NR.") && !/SETTINGS|SURCHARGE/.test(r.code)).map((r) => ({ value: r.code, label: r.name })) },
          { name: "eventDate", label: "Date of payment or credit, whichever is earlier", type: "date", required: true }, { ...amount("amount", "Amount in rupees", "Convert at State Bank of India's telegraphic transfer buying rate of that date"), required: true },
          { name: "treatyRate", label: "Treaty rate, %", max: 6, hint: "From the tax treaty with that country. Blank uses the Act" }, { name: "treatyArticle", label: "Treaty article", max: 60 }, { name: "form145Reference", label: "Form 145 acknowledgement", max: 26, hint: "26 characters, if already filed" },
          { name: "grossUp", label: "The client bears the tax (gross up)", type: "checkbox" }]}
        onSubmit={async (v) => { await api.post("/withholding/non-residents/payments", { clientId, ...blankToNull(v), grossUp: v.grossUp === "true" }); await refresh(); toast.success("Recorded. Send its journal for approval."); }}>
        {(v) => <Live path="/withholding/non-residents/preview" ready={!!v.partyId && !!v.ruleCode} values={v} body={{ clientId, ...blankToNull(v), form145Reference: null, grossUp: v.grossUp === "true" }}>{(d) => <>
          <p className="font-semibold">TDS ₹{formatINR(d.taxAmount)} at {d.rate}% ({d.basis}) on ₹{formatINR(d.taxableAmount)} · pay ₹{formatINR(d.net)}</p>
          <p className="mt-0.5 text-xs text-muted">{d.reason}. Act rate {d.actRate}%{d.treatyRate ? `, treaty rate ${d.treatyRate}%` : ""}. Before remitting: {d.remittanceForm}.</p></>}</Live>}
      </FormDialog>}
    </Card>
  );
}

const CATEGORY = [["K", "Company"], ["M", "Branch of a company"], ["F", "Firm"], ["P", "Association of persons"], ["T", "Trust"], ["J", "Artificial juridical person"], ["B", "Body of individuals"], ["Q", "Individual or HUF"]].map(([value, label]) => ({ value, label }));

/** Named in every quarterly statement. */
export function DeductorButton({ clientId }: { clientId: string }) {
  const [form, setForm] = useState<Deductor | null>(null);
  return <>
    <Button size="sm" variant="secondary" onClick={() => attempt(async () => setForm(await api.get<Deductor>(`/withholding/deductor?clientId=${clientId}`)))}>Person responsible</Button>
    {form && <FormDialog title="Person responsible for TDS" description="Named in every quarterly statement, with the client's address." onClose={() => setForm(null)}
      initial={{ category: form.category, personName: form.personName ?? "", designation: form.designation ?? "", phone: form.phone ?? "", email: form.email ?? "" }}
      fields={[{ name: "category", label: "Kind of deductor", type: "select", required: true, options: CATEGORY }, { name: "personName", label: "Name", required: true, max: 75 }, { name: "designation", label: "Designation", required: true, max: 20 },
        { name: "personPan", label: "PAN", max: 10, hint: form.personPanMasked ? `Stored: ${form.personPanMasked}. Leave empty to keep it` : undefined, required: !form.personPanMasked }, { name: "phone", label: "Phone, 10 digits", required: true, max: 10 }, { name: "email", label: "Email", type: "email", required: true, max: 75 }]}
      onSubmit={async (v) => { await api.put("/withholding/deductor", { clientId, ...v }); toast.success("Saved"); }} />}
  </>;
}

/** Asks the server for the tax as the form is filled in. */
function Live({ path, ready, values, body, children }: { path: string; ready: boolean; values: Values; body: unknown; children: (d: Record<string, string>) => ReactNode }) {
  const [settled, setSettled] = useState("");
  const text = JSON.stringify(body), ok = ready && !!values.eventDate && /^\d[\d,]*(\.\d{1,2})?$/.test(values.amount);
  useEffect(() => { const t = setTimeout(() => setSettled(text), 350); return () => clearTimeout(t); }, [text]);
  const p = useQuery({ queryKey: ["withholding-preview", path, settled], enabled: ok && !!settled, retry: false, queryFn: () => { const b = JSON.parse(settled) as { amount: string }; return api.post<Record<string, string>>(path, { ...b, amount: b.amount.replace(/,/g, "") }); } });
  if (!ok) return null;
  if (p.isError) return <p className="text-sm text-danger sm:col-span-full">{p.error.message}</p>;
  if (!p.data) return <p className="text-sm text-muted sm:col-span-full">Calculating…</p>;
  return <div className="rounded-md bg-mint p-3 text-sm sm:col-span-full">{children(p.data)}{String(p.data.provisional) === "true" && <p className="mt-1 text-xs text-[#8a5a12]">The rate has not been approved in Tax rules yet, so this cannot be recorded.</p>}</div>;
}
