import { Eye, EyeOff } from "lucide-react";
import { useState } from "react";
import { attempt } from "@/components/form-dialog";
import { api } from "@/lib/api";

/** A masked number with a button that shows it in full. Each view is written to the audit log. */
export function Reveal({ masked, path, allowed, what }: { masked: string; path: string; allowed: boolean; what: string }) {
  const [value, setValue] = useState<string | null>(null);
  const Icon = value ? EyeOff : Eye;
  return (
    <span className="inline-flex items-center gap-1.5 font-mono">
      {value ?? masked}
      {allowed && <button type="button" className="cursor-pointer rounded p-1 text-muted hover:bg-mint hover:text-ink" aria-label={value ? `Hide ${what}` : `Show ${what}`} title={value ? "Hide" : "Show (this is recorded in the audit log)"}
        onClick={() => (value ? setValue(null) : attempt(async () => setValue((await api.post<{ value: string }>(path)).value)))}><Icon className="h-3.5 w-3.5" /></button>}
    </span>
  );
}
