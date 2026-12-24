import { Link, useSearchParams } from "react-router-dom";
import { ClientSelect, useClient } from "@/components/client-select";
import { EmptyState, ErrorState, PageHeader, Skeleton } from "@/components/common";
import { Card, Field, Tabs, TabsContent, TabsList, TabsTrigger } from "@/components/ui";
import { AssetsTab } from "./AssetsTab";
import { ChallansTab } from "./ChallansTab";
import { IncomeTab } from "./IncomeTab";
import { NoticesTab } from "./NoticesTab";
import { ReconciliationTab } from "./ReconciliationTab";
import { ReturnsTab } from "./ReturnsTab";
import { WithholdingTab } from "./WithholdingTab";

export function TaxPage() {
  const [params, setParams] = useSearchParams();
  const clientId = params.get("clientId"), tab = params.get("tab") ?? "returns";
  const client = useClient(clientId);
  const tabs = [["returns", "Returns", ReturnsTab], ["reconciliation", "GSTR-2B matching", ReconciliationTab], ["tds", "TDS & TCS", WithholdingTab], ["challans", "Challans", ChallansTab],
    ["income", "AIS & 26AS", IncomeTab], ["assets", "Fixed assets", AssetsTab], ["notices", "Notices", NoticesTab]] as const;
  return (
    <div>
      <PageHeader title="GST & income tax" description="Everything is calculated from the posted books and the approved tax rules." />
      <Card className="mb-5 flex flex-wrap items-end gap-3 p-4">
        <Field label="Client" htmlFor="t-client" className="min-w-72 flex-1"><ClientSelect id="t-client" value={clientId} onChange={(v) => setParams({ clientId: v, tab }, { replace: true })} /></Field>
        {clientId && <p className="flex gap-3 pb-2 text-sm"><Link className="text-emerald hover:underline" to={`/accounting?clientId=${clientId}`}>Books</Link><Link className="text-emerald hover:underline" to={`/compliance?clientId=${clientId}`}>Due dates</Link></p>}
      </Card>
      {!clientId ? <Card><EmptyState title="Choose a client" description="Select a client to see its taxes." /></Card>
        : client.isError ? <ErrorState error={client.error} /> : !client.data ? <Skeleton className="h-64" /> : (
          <Tabs value={tab} onValueChange={(v) => setParams({ clientId, tab: v }, { replace: true })}>
            <TabsList aria-label="Tax sections">{tabs.map(([k, l]) => <TabsTrigger key={k} value={k}>{l}</TabsTrigger>)}</TabsList>
            {tabs.map(([k, , Tab]) => <TabsContent key={k} value={k} className="mt-5"><Tab key={clientId} clientId={clientId} /></TabsContent>)}
          </Tabs>
        )}
    </div>
  );
}
