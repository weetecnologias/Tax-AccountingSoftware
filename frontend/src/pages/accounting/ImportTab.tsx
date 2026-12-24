import { useQueryClient } from "@tanstack/react-query";
import { Upload } from "lucide-react";
import { useState } from "react";
import { Link } from "react-router-dom";
import { attempt } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Field, Input, Table, Td, Th } from "@/components/ui";
import { api } from "@/lib/api";
import { taxYearOf, todayIso } from "@/lib/periods";
import { formatINR } from "@/lib/money";
import { formatDate, humanize } from "@/lib/utils";

type Preview = { ledgers: { name: string; tallyGroup: string; type: string; openingBalance: string; debit: boolean; accountId: string | null; accountName: string | null }[]; vouchers: number; alreadyImported: number; from: string | null; to: string | null; openingDifference: string; problems: string[]; ledgersCreated: number | null; journalsCreated: number | null };

export function ImportTab({ clientId, active }: { clientId: string; active: boolean }) {
  const queryClient = useQueryClient();
  const [file, setFile] = useState<File | null>(null);
  const [openingOn, setOpeningOn] = useState(`${taxYearOf(todayIso())}-04-01`);
  const [preview, setPreview] = useState<Preview | null>(null);
  const [busy, setBusy] = useState("");
  const run = async (commit: boolean) => {
    setBusy(commit ? "commit" : "check");
    await attempt(async () => {
      const fd = new FormData();
      fd.append("file", file!); fd.append("clientId", clientId); fd.append("openingOn", openingOn); fd.append("commit", String(commit));
      setPreview(await api.post<Preview>("/imports/tally", fd));
      if (commit) await queryClient.invalidateQueries({ queryKey: ["accounting", clientId] });
    });
    setBusy("");
  };
  const done = preview?.journalsCreated != null;
  return (
    <div className="space-y-5">
      <Card>
        <CardHeader title="Bring books from Tally" description="In Tally, export the masters and the day book as XML. Check the file first; nothing is saved until you import." />
        <div className="flex flex-wrap items-end gap-3 p-5">
          <Field label="Tally XML file" htmlFor="im-file"><input id="im-file" type="file" accept=".xml" onChange={(e) => { setFile(e.target.files?.[0] ?? null); setPreview(null); }} className="block text-sm file:mr-3 file:cursor-pointer file:rounded-md file:border-0 file:bg-mint file:px-3 file:py-2 file:text-sm file:font-medium file:text-primary" /></Field>
          <Field label="Opening balances on" htmlFor="im-date"><Input id="im-date" type="date" value={openingOn} onChange={(e) => { setOpeningOn(e.target.value); setPreview(null); }} /></Field>
          <Button variant="secondary" disabled={!file || !openingOn} loading={busy === "check"} onClick={() => run(false)}>Check file</Button>
          <Button disabled={!preview || done || preview.problems.length > 0 || !active} loading={busy === "commit"} onClick={() => run(true)}><Upload className="h-4 w-4" /> Import</Button>
        </div>
        {!active && <p className="px-5 pb-4 text-sm text-[#8a5a12]">The client must be active before importing.</p>}
      </Card>
      {preview && <Card>
        <CardHeader title={done ? "Imported" : "What will be imported"} description={`${preview.ledgers.length} ledgers, ${preview.vouchers} vouchers${preview.from ? ` from ${formatDate(preview.from)} to ${formatDate(preview.to)}` : ""}${preview.alreadyImported ? `, ${preview.alreadyImported} already imported` : ""}`} />
        {done && <p className="border-b border-line bg-mint px-5 py-3 text-sm">{preview.ledgersCreated} ledgers and {preview.journalsCreated} draft journals created. <Link className="font-medium text-emerald hover:underline" to={`/accounting?clientId=${clientId}&tab=journals`}>Open the journals</Link> to send them for approval together.</p>}
        {preview.problems.length > 0 && <ul role="alert" className="list-disc space-y-1 border-b border-line bg-danger-soft px-9 py-3 text-sm text-danger">{preview.problems.map((p) => <li key={p}>{p}</li>)}</ul>}
        {preview.openingDifference !== "0.00" && <p className="border-b border-line px-5 py-3 text-sm text-[#8a5a12]">Opening balances differ by ₹{formatINR(preview.openingDifference)}.</p>}
        <Table><thead><tr><Th>Tally ledger</Th><Th>Tally group</Th><Th>Type</Th><Th className="text-right">Opening</Th><Th>Goes to</Th></tr></thead>
          <tbody>{preview.ledgers.map((l) => <tr key={l.name}><Td>{l.name}</Td><Td className="text-muted">{l.tallyGroup}</Td><Td>{humanize(l.type)}</Td><Td className="text-right font-mono">{l.openingBalance === "0.00" ? "—" : `${formatINR(l.openingBalance)} ${l.debit ? "Dr" : "Cr"}`}</Td><Td>{l.accountName ?? <Badge tone="info">New ledger</Badge>}</Td></tr>)}</tbody></Table>
      </Card>}
    </div>
  );
}
