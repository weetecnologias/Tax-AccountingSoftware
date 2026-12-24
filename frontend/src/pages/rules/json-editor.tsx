import { Plus, Trash2 } from "lucide-react";
import { Button, Input } from "@/components/ui";

export type Json = string | number | boolean | null | Json[] | { [k: string]: Json };
type Row = { [k: string]: Json };

/** Layout of rows that may be added to lists that are still empty. */
const NEW_ROWS: Record<string, Row> = { overrides: { periodEnd: "", dueDate: "", notification: "" }, items: { key: "", value: "" }, slabs: { upTo: "", rate: "" } };

const WORDS: Record<string, string> = { gst: "GST", tds: "TDS", tcs: "TCS", itc: "ITC", hsn: "HSN", pan: "PAN", ltcg: "LTCG", stcg: "STCG" };
/** "ltcgEquityRate" → "LTCG equity rate" */
export function labelOf(key: string): string {
  const s = key.replace(/([a-z0-9])([A-Z])/g, "$1 $2").split(" ").map((w) => WORDS[w.toLowerCase()] ?? w.toLowerCase()).join(" ");
  return s.charAt(0).toUpperCase() + s.slice(1);
}

export function blankLike(row: Json): Json {
  if (Array.isArray(row)) return [];
  if (row !== null && typeof row === "object") return Object.fromEntries(Object.entries(row).map(([k, v]) => [k, blankLike(v)]));
  return typeof row === "boolean" ? false : "";
}

/** Edits a rule's values as a form, whatever the rule contains, so an amendment never needs a programmer. */
export function JsonEditor({ value, onChange, name = "", readOnly }: { value: Json; onChange: (v: Json) => void; name?: string; readOnly?: boolean }) {
  if (Array.isArray(value)) {
    const rows = value as Json[];
    const template = rows[0] !== undefined ? blankLike(rows[0]) : NEW_ROWS[name];
    const objects = rows.every((r) => r !== null && typeof r === "object" && !Array.isArray(r));
    const keys = objects ? [...new Set(rows.flatMap((r) => Object.keys(r as Row)))] : [];
    return (
      <div className="space-y-2">
        {rows.length === 0 && <p className="text-sm text-muted">None.</p>}
        {rows.length > 0 && (
          <div className="overflow-x-auto rounded-md border border-line">
            <table className="w-full text-sm">
              {objects && <thead><tr className="bg-page text-left text-xs text-muted">{keys.map((k) => <th key={k} className="px-2 py-1.5 font-medium">{labelOf(k)}</th>)}{!readOnly && <th className="w-10" />}</tr></thead>}
              <tbody>
                {rows.map((r, i) => (
                  <tr key={i} className="border-t border-line align-top">
                    {objects ? keys.map((k) => (
                      <td key={k} className="min-w-28 px-2 py-1.5"><JsonEditor name={k} readOnly={readOnly} value={(r as Row)[k] ?? ""} onChange={(v) => onChange(rows.map((x, n) => (n === i ? { ...(x as Row), [k]: v } : x)))} /></td>
                    )) : <td className="px-2 py-1.5"><JsonEditor name={name} readOnly={readOnly} value={r} onChange={(v) => onChange(rows.map((x, n) => (n === i ? v : x)))} /></td>}
                    {!readOnly && <td className="px-1 py-1.5"><Button variant="ghost" size="icon" aria-label={`Remove row ${i + 1}`} onClick={() => onChange(rows.filter((_, n) => n !== i))}><Trash2 className="h-4 w-4" /></Button></td>}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        {!readOnly && template !== undefined && <Button size="sm" variant="secondary" onClick={() => onChange([...rows, template])}><Plus className="h-3.5 w-3.5" /> Add row</Button>}
      </div>
    );
  }
  if (value !== null && typeof value === "object") {
    const o = value as Row;
    return (
      <div className="grid gap-3 sm:grid-cols-2">
        {Object.entries(o).map(([k, v]) => {
          const nested = v !== null && typeof v === "object";
          return (
            <div key={k} className={nested ? "sm:col-span-full" : undefined}>
              <p className="mb-1 text-xs font-medium text-muted">{labelOf(k)}</p>
              <JsonEditor name={k} readOnly={readOnly} value={v} onChange={(x) => onChange({ ...o, [k]: x })} />
            </div>
          );
        })}
      </div>
    );
  }
  if (typeof value === "boolean") return <input type="checkbox" aria-label={labelOf(name)} className="h-4 w-4 accent-emerald" disabled={readOnly} checked={value} onChange={(e) => onChange(e.target.checked)} />;
  if (readOnly) return <span className="text-sm tabular-nums">{value === null || value === "" ? <span className="text-muted">—</span> : String(value)}</span>;
  return <Input aria-label={labelOf(name)} value={value === null ? "" : String(value)} onChange={(e) => onChange(e.target.value)} />;
}
