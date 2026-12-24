import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ErrorState, LoadingRows } from "@/components/common";
import { attempt } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Table, Td, Th } from "@/components/ui";
import { api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { useAssistant } from "../assistant/AssistantPage";

type Integration = { name: string; purpose: string; connected: boolean; today: string; needed: string | null };

export function ConnectionsTab() {
  const { can } = useAuth();
  const queryClient = useQueryClient();
  const list = useQuery({ queryKey: ["integrations"], queryFn: () => api.get<Integration[]>("/integrations") });
  const assistant = useAssistant();
  const a = assistant.data;
  return (
    <div className="space-y-5">
      <Card>
        <CardHeader title="Outside services" description="What this server is connected to, and how the work is done where it is not." />
        {list.isError ? <ErrorState error={list.error} /> : <Table><thead><tr><Th>Service</Th><Th>Status</Th><Th>How it works today</Th><Th>Needed to connect</Th></tr></thead>
          <tbody>{!list.data ? <LoadingRows cols={4} /> : list.data.map((i) => <tr key={i.name}><Td><p className="font-medium">{i.name}</p><p className="text-xs text-muted">{i.purpose}</p></Td><Td>{i.connected ? <Badge tone="success">Connected</Badge> : <Badge>Not connected</Badge>}</Td><Td className="text-sm">{i.today}</Td><Td className="text-sm text-muted">{i.needed ?? "—"}</Td></tr>)}</tbody></Table>}
      </Card>
      <Card>
        <CardHeader title="Assistant" description="Off by default. When on, questions and headline figures are sent to Anthropic's Claude with names, PAN, GSTIN, TAN, email and phone removed. Anthropic keeps them for 30 days." />
        <div className="flex items-center justify-between gap-3 p-5 text-sm"><span>{!a?.available ? "Not set up on this server." : a.enabled ? "On for your firm." : "Off for your firm."}</span>
          {can("SETTINGS_WRITE") && a?.available && <Button variant={a.enabled ? "secondary" : "primary"} onClick={() => attempt(async () => { queryClient.setQueryData(["assistant"], await api.put("/assistant", { enabled: !a.enabled })); }, a.enabled ? "Assistant switched off" : "Assistant switched on")}>{a.enabled ? "Switch off" : "Switch on"}</Button>}</div>
      </Card>
    </div>
  );
}
