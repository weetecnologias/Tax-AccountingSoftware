import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Bell } from "lucide-react";
import { Popover } from "radix-ui";
import { useEffect, useState } from "react";
import { useNavigate } from "react-router-dom";
import { attempt } from "@/components/form-dialog";
import { Button } from "@/components/ui";
import { api } from "@/lib/api";
import { currentSubscription, disablePush, enablePush, pushSupported } from "@/lib/push";
import { cn, formatDateTime } from "@/lib/utils";

type Item = { id: string; kind: string; severity: "INFO" | "WARNING" | "URGENT"; title: string; body: string | null; link: string | null; createdAt: string; readAt: string | null };

export function NotificationBell({ className }: { className?: string }) {
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [open, setOpen] = useState(false);
  const [push, setPush] = useState<boolean | null>(null);
  const inbox = useQuery({ queryKey: ["notifications"], queryFn: () => api.get<{ unread: number; items: Item[] }>("/notifications"), refetchInterval: 60_000 });
  const refresh = () => queryClient.invalidateQueries({ queryKey: ["notifications"] });
  useEffect(() => { if (open && push === null) currentSubscription().then((s) => setPush(!!s)).catch(() => setPush(false)); }, [open, push]);
  const unread = inbox.data?.unread ?? 0;

  const go = async (n: Item) => {
    if (!n.readAt) { await attempt(() => api.post(`/notifications/${n.id}/read`)); refresh(); }
    if (n.link) { setOpen(false); navigate(n.link); }
  };
  const toggle = async () => {
    const on = !push;
    if (await attempt(on ? enablePush : disablePush, on ? "This device will show alerts" : "Alerts switched off on this device")) setPush(on);
  };

  return (
    <Popover.Root open={open} onOpenChange={setOpen}>
      <Popover.Trigger className={cn("relative cursor-pointer rounded-md p-2 hover:bg-mint", className)} aria-label={`Notifications, ${unread} unread`}>
        <Bell className="h-5 w-5" aria-hidden />
        {unread > 0 && <span className="absolute -top-0.5 -right-0.5 min-w-4.5 rounded-full bg-danger px-1 text-center text-[11px] leading-4.5 font-semibold text-white">{unread > 99 ? "99+" : unread}</span>}
      </Popover.Trigger>
      <Popover.Portal>
        <Popover.Content align="end" sideOffset={6} className="z-50 w-96 max-w-[calc(100vw-2rem)] rounded-card border border-line bg-white shadow-xl">
          <div className="flex items-center justify-between border-b border-line px-4 py-3">
            <p className="font-semibold">Notifications</p>
            {unread > 0 && <button type="button" className="cursor-pointer text-xs text-emerald hover:underline" onClick={async () => { await attempt(() => api.post("/notifications/read-all")); refresh(); }}>Mark all read</button>}
          </div>
          <ul className="max-h-96 divide-y divide-line overflow-y-auto">
            {inbox.isError && <li className="px-4 py-6 text-sm text-danger">Could not load notifications.</li>}
            {inbox.data?.items.length === 0 && <li className="px-4 py-6 text-center text-sm text-muted">Nothing yet.</li>}
            {inbox.data?.items.map((n) => (
              <li key={n.id}>
                <button type="button" onClick={() => go(n)} className={cn("w-full cursor-pointer px-4 py-3 text-left hover:bg-mint/50", !n.readAt && "bg-mint/30")}>
                  <p className={cn("text-sm", !n.readAt && "font-medium", n.severity === "URGENT" && "text-danger")}>{n.title}</p>
                  {n.body && <p className="mt-0.5 text-xs text-muted">{n.body}</p>}
                  <p className="mt-1 text-[11px] text-muted">{formatDateTime(n.createdAt)}</p>
                </button>
              </li>
            ))}
          </ul>
          {pushSupported() && push !== null && (
            <div className="flex items-center justify-between gap-3 border-t border-line px-4 py-3 text-xs text-muted">
              <span>{push ? "This device shows alerts even when TaxPilot is closed." : "Get alerts on this device when TaxPilot is closed."}</span>
              <Button size="sm" variant="secondary" onClick={toggle}>{push ? "Turn off" : "Turn on"}</Button>
            </div>
          )}
        </Popover.Content>
      </Popover.Portal>
    </Popover.Root>
  );
}
