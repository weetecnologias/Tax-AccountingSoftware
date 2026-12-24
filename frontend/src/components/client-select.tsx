import { useQuery } from "@tanstack/react-query";
import { Search } from "lucide-react";
import { useState } from "react";
import { Input, Select } from "@/components/ui";
import { useClientOptions } from "@/hooks/useAccounting";
import { api } from "@/lib/api";
import type { ClientDetail } from "@/types/api";

export const useClient = (id: string | null) => useQuery({ queryKey: ["client", id], queryFn: () => api.get<ClientDetail>(`/clients/${id}`), enabled: !!id });

/** Search box plus list, used wherever a page works on one client. */
export function ClientSelect({ id, value, onChange, allLabel = "Choose a client…" }: { id: string; value: string | null; onChange: (id: string) => void; allLabel?: string }) {
  const [search, setSearch] = useState("");
  const clients = useClientOptions(search);
  const current = useClient(value);
  return (
    <div className="flex gap-2">
      <div className="relative w-48">
        <Search className="pointer-events-none absolute top-2.5 left-3 h-4 w-4 text-muted" aria-hidden />
        <Input aria-label="Search clients" placeholder="Search" value={search} onChange={(e) => setSearch(e.target.value)} className="pl-9" />
      </div>
      <Select id={id} value={value ?? ""} onChange={(e) => onChange(e.target.value)} className="flex-1">
        <option value="">{allLabel}</option>
        {value && current.data && !clients.data?.items.some((c) => c.id === value) && <option value={value}>{current.data.displayName} · {current.data.clientCode}</option>}
        {clients.data?.items.map((c) => <option key={c.id} value={c.id}>{c.displayName} · {c.clientCode}</option>)}
      </Select>
    </div>
  );
}
