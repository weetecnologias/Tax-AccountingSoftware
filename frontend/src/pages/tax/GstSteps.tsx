import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Check, TriangleAlert } from "lucide-react";
import { useState, type ReactNode } from "react";
import { useNavigate } from "react-router-dom";
import { ErrorState, Skeleton } from "@/components/common";
import { attempt } from "@/components/form-dialog";
import { Badge, Button } from "@/components/ui";
import { api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import type { Period } from "@/lib/periods";
import { cn, formatDate } from "@/lib/utils";
import { gstLink, type Filing } from "./common";

type Progress = { clientActive: boolean; sales: number; purchases: number; notPosted: number; supplierDocuments: number; toCheck: number };
type Step = { title: string; done: boolean; text: string; warning?: string | false; action?: ReactNode };
const many = (n: number, one: string) => `${n} ${one}${n === 1 ? "" : "s"}`;

/** What is done and what comes next for one GSTIN and one period. */
export function GstSteps({ clientId, reg, period }: { clientId: string; reg: string; period: Period }) {
  const { can } = useAuth();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [busy, setBusy] = useState("");
  // Invoices, matching and approvals change these figures on other screens, so an old copy is never enough
  const fresh = { staleTime: 0, refetchOnMount: "always" as const };
  const progress = useQuery({ ...fresh, queryKey: ["gst", reg, "progress", period.start, period.end], queryFn: () => api.get<Progress>(`/gst/${reg}/progress?from=${period.start}&to=${period.end}`) });
  // Opened one by one, because only the full return tells whether the books changed since
  const returns = useQuery({
    ...fresh,
    queryKey: ["returns", clientId, "gst", reg, period.start, period.end],
    queryFn: async () => {
      const all = (await api.get<Filing[]>(`/returns?clientId=${clientId}&from=${period.end}&to=${period.end}`)).filter((f) => f.gstRegistrationId === reg && f.periodStart === period.start);
      const [one, three] = await Promise.all(["GSTR1", "GSTR3B"].map(async (type) => { const f = all.find((x) => x.type === type); return f ? api.get<Filing>(`/returns/${f.id}`) : null; }));
      return { one, three };
    },
  });
  const failed = progress.isError ? progress : returns.isError ? returns : null;
  if (failed) return <ErrorState error={failed.error} onRetry={() => failed.refetch()} />;
  if (!progress.data || !returns.data) return <Skeleton className="m-5 h-56" />;
  const p = progress.data, { one, three } = returns.data, write = can("TAX_WRITE"), bills = p.sales + p.purchases;

  const prepare = async (type: string) => {
    setBusy(type);
    await attempt(async () => { const f = await api.put<Filing>("/returns", { clientId, type, gstRegistrationId: reg, periodStart: period.start, periodEnd: period.end, inputs: {} }); void queryClient.invalidateQueries({ queryKey: ["returns"] }); navigate(`/returns/${f.id}`); });
    setBusy("");
  };
  const returnStep = (type: "GSTR1" | "GSTR3B", f: Filing | null, first: string, file: string): Step => ({
    title: type === "GSTR1" ? "GSTR-1: your sales" : "GSTR-3B: tax to pay", done: f?.status === "FILED",
    text: !f ? first : f.status === "DRAFT" ? "Calculated. Check it and send it for approval." : f.status === "IN_REVIEW" ? "Waiting for approval." : f.status === "APPROVED" ? file : `Filed on ${formatDate(f.filedOn!)}, acknowledgement ${f.referenceNo}.`,
    warning: f?.booksChanged && "The books, GSTR-2B or the tax rules changed after this was calculated. Open it to recalculate.",
    action: f ? <Button size="sm" variant="secondary" onClick={() => navigate(`/returns/${f.id}`)}>{f.status === "IN_REVIEW" && !f.booksChanged && f.allowedActions.includes("APPROVE") ? "Check and approve" : "Open"}</Button>
      : write && <Button size="sm" variant="secondary" loading={busy === type} disabled={!p.clientActive || !!busy} onClick={() => prepare(type)}>Prepare</Button>,
  });
  const steps: Step[] = [
    { title: "Enter and post the invoices", done: bills > 0 && p.notPosted === 0, text: bills ? `${many(p.sales, "sales document")} and ${many(p.purchases, "purchase document")} are posted.` : "No invoices are posted for this period. A return prepared now would be nil.",
      warning: p.notPosted > 0 && `${many(p.notPosted, "document")} not posted yet. Returns leave ${p.notPosted === 1 ? "it" : "them"} out.`,
      action: <Button size="sm" variant="secondary" onClick={() => navigate(`/accounting?clientId=${clientId}&tab=invoices`)}>Open invoices</Button> },
    returnStep("GSTR1", one, "Calculated from the posted sales.", "Approved. Download the portal file, take it through the GST offline tool to the portal, then record the filing here."),
    { title: "GSTR-2B: what suppliers reported", done: p.supplierDocuments > 0, text: p.supplierDocuments ? `${many(p.supplierDocuments, "supplier document")} uploaded and compared with your purchases.` : "Download the JSON file from the GST portal and upload it. Without it, purchases get no credit.",
      warning: p.toCheck > 0 && `${many(p.toCheck, "document")} not fully matched. Check before GSTR-3B.`,
      action: <Button size="sm" variant="secondary" onClick={() => navigate(gstLink(clientId, "reconciliation", reg, period))}>{p.supplierDocuments ? "Open matching" : write ? "Upload GSTR-2B" : "Open"}</Button> },
    returnStep("GSTR3B", three, "Tax on sales less credit on matched purchases.", "Approved. Enter these figures on the GST portal, pay and file there, then record the filing here."),
  ];
  const next = steps.findIndex((s) => !s.done);
  return (
    <>
      {!p.clientActive && <p className="mx-5 mt-4 rounded-md bg-warning-soft px-3 py-2 text-sm text-[#8a5a12]">This client is not active yet, so returns cannot be prepared. A partner must approve the client first.</p>}
      <ol className="divide-y divide-line" aria-label={`GST steps for ${period.label}`}>
        {steps.map((s, i) => (
          <li key={s.title} className={cn("flex flex-wrap items-center gap-x-4 gap-y-2 px-5 py-3.5", i === next && "bg-mint/40")}>
            <span className={cn("flex h-7 w-7 shrink-0 items-center justify-center rounded-full border text-sm font-semibold", s.done ? "border-emerald bg-emerald text-white" : "border-line bg-card text-muted")}>{s.done ? <Check className="h-4 w-4" aria-label="Done" /> : i + 1}</span>
            <div className="min-w-56 flex-1 text-sm">
              <p className="font-medium">{s.title} {i === next && <Badge tone="success" className="ml-1">Next</Badge>}</p>
              <p className="text-muted">{s.text}</p>
              {s.warning && <p className="mt-0.5 flex items-start gap-1.5 text-[#8a5a12]"><TriangleAlert className="mt-0.5 h-3.5 w-3.5 shrink-0" />{s.warning}</p>}
            </div>
            {s.action}
          </li>))}
      </ol>
      {next < 0 && <p className="border-t border-line px-5 py-3 text-sm font-medium text-emerald">GST for {period.label} is finished.</p>}
    </>
  );
}
