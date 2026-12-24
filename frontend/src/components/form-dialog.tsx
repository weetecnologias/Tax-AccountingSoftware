import { useState, type ReactNode } from "react";
import { toast } from "sonner";
import { Button, Dialog, Field, Input, Select, Textarea } from "@/components/ui";
import { ApiError } from "@/lib/api";

export type FormField = {
  name: string;
  label: string;
  type?: "text" | "date" | "email" | "password" | "number" | "textarea" | "select" | "checkbox" | "file" | "amount";
  required?: boolean;
  options?: { value: string; label: string }[];
  hint?: string;
  accept?: string;
  max?: number;
  /** Takes the whole row; other fields sit two to a row. */
  full?: boolean;
  /** Shown only when this returns true for the values typed so far. */
  when?: (v: Values) => boolean;
};
export type Values = Record<string, string>;

/** Dialog for short forms: labels, required checks and server field errors are handled once here. */
export function FormDialog({ title, description, fields, initial = {}, submitLabel = "Save", tone = "primary", children, onSubmit, onClose, onChange }: {
  title: string; description?: string; fields: FormField[]; initial?: Values; submitLabel?: string; tone?: "primary" | "danger" | "success";
  children?: ReactNode | ((v: Values) => ReactNode); onClose: () => void; onChange?: (v: Values) => void;
  /** Throw to keep the dialog open and show the message. */
  onSubmit: (v: Values, files: Record<string, File | undefined>) => Promise<unknown>;
}) {
  const [values, setValues] = useState<Values>(() => Object.fromEntries(fields.map((f) => [f.name, initial[f.name] ?? (f.type === "checkbox" ? "false" : "")])));
  const [files, setFiles] = useState<Record<string, File | undefined>>({});
  const [errors, setErrors] = useState<Values>({});
  const [message, setMessage] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const shown = fields.filter((f) => !f.when || f.when(values));
  const set = (name: string, value: string) => {
    const next = { ...values, [name]: value };
    setValues(next);
    setErrors((e) => ({ ...e, [name]: "" }));
    onChange?.(next);
  };

  const submit = async () => {
    const missing: Values = {};
    for (const f of shown) if (f.required && (f.type === "file" ? !files[f.name] : !values[f.name].trim())) missing[f.name] = "Required";
    setErrors(missing);
    setMessage(null);
    if (Object.keys(missing).length) return;
    setBusy(true);
    try {
      const clean: Values = {};
      for (const f of shown) clean[f.name] = f.type === "password" ? values[f.name] : f.type === "amount" ? values[f.name].replace(/,/g, "").trim() : values[f.name].trim();
      await onSubmit(clean, files);
      onClose();
    } catch (e) {
      const byField: Values = {};
      const rest: string[] = [];
      if (e instanceof ApiError) for (const fe of e.fieldErrors) {
        const name = fe.field.split(".").pop() ?? "";
        if (shown.some((f) => f.name === name)) byField[name] = fe.message; else rest.push(fe.message);
      }
      setErrors(byField);
      if (rest.length || !Object.keys(byField).length) setMessage(rest.join(" ") || (e instanceof Error ? e.message : "The action failed"));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Dialog open onOpenChange={(o) => !o && !busy && onClose()} title={title} description={description} wide={fields.length > 4}
      footer={<><Button variant="secondary" disabled={busy} onClick={onClose}>Cancel</Button><Button variant={tone} loading={busy} onClick={submit}>{submitLabel}</Button></>}>
      <form noValidate onSubmit={(e) => { e.preventDefault(); void submit(); }} className={`grid gap-4 ${fields.length > 4 ? "sm:grid-cols-2" : ""}`}>
        {shown.map((f) => {
          const id = `f-${f.name}`;
          const common = { id, value: values[f.name], "aria-invalid": !!errors[f.name], onChange: (e: { target: { value: string } }) => set(f.name, e.target.value) };
          if (f.type === "checkbox") return (
            <label key={f.name} className="flex items-center gap-2 text-sm">
              <input id={id} type="checkbox" className="h-4 w-4 accent-emerald" checked={values[f.name] === "true"} onChange={(e) => set(f.name, String(e.target.checked))} /> {f.label}
            </label>
          );
          return (
            <Field key={f.name} label={f.label} htmlFor={id} required={f.required} error={errors[f.name] || undefined} hint={f.hint} className={f.full || f.type === "textarea" ? "sm:col-span-full" : undefined}>
              {f.type === "select" ? <Select {...common}><option value="">Choose…</option>{f.options?.map((o) => <option key={o.value} value={o.value}>{o.label}</option>)}</Select>
                : f.type === "textarea" ? <Textarea {...common} maxLength={f.max ?? 2000} />
                : f.type === "file" ? <input id={id} type="file" accept={f.accept} aria-invalid={!!errors[f.name]} onChange={(e) => { setFiles({ ...files, [f.name]: e.target.files?.[0] }); setErrors((x) => ({ ...x, [f.name]: "" })); }}
                    className="block w-full text-sm file:mr-3 file:cursor-pointer file:rounded-md file:border-0 file:bg-mint file:px-3 file:py-2 file:text-sm file:font-medium file:text-primary" />
                : <Input {...common} type={f.type === "amount" ? "text" : f.type ?? "text"} inputMode={f.type === "amount" ? "decimal" : undefined} maxLength={f.max} autoComplete={f.type === "password" ? "new-password" : "off"} />}
            </Field>
          );
        })}
        {typeof children === "function" ? children(values) : children}
        {message && <p role="alert" className="text-sm text-danger sm:col-span-full">{message}</p>}
        <button type="submit" className="hidden" aria-hidden tabIndex={-1} />
      </form>
    </Dialog>
  );
}

/** Runs an action from a button and reports the outcome. */
export async function attempt(action: () => Promise<unknown>, done?: string) {
  try {
    await action();
    if (done) toast.success(done);
    return true;
  } catch (e) {
    toast.error(e instanceof ApiError ? (e.fieldErrors[0]?.message ?? e.message) : "Something went wrong. Please try again.");
    return false;
  }
}

export const blankToNull = (v: Values): Record<string, string | null> => Object.fromEntries(Object.entries(v).map(([k, x]) => [k, x === "" ? null : x]));
