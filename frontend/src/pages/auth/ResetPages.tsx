import { useState, type FormEvent } from "react";
import { Link, useNavigate } from "react-router-dom";
import { toast } from "sonner";
import { Button, Card, Field, Input } from "@/components/ui";
import { api, ApiError } from "@/lib/api";
import { passwordSchema } from "@/validation/ids";

const problem = (e: unknown) => (e instanceof ApiError ? (e.fieldErrors[0]?.message ?? e.message) : "Something went wrong. Please try again.");

export function ForgotPasswordPage() {
  const [email, setEmail] = useState("");
  const [sent, setSent] = useState(false);
  const [error, setError] = useState<string>();
  const [busy, setBusy] = useState(false);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(undefined);
    try {
      await api.post("/auth/forgot-password", { email });
      setSent(true);
    } catch (x) {
      setError(problem(x));
    } finally {
      setBusy(false);
    }
  };
  return (
    <div className="flex min-h-screen items-center justify-center p-6">
      <Card className="w-full max-w-md p-6">
        <h1 className="text-lg font-semibold text-primary">Reset your password</h1>
        {sent ? <p className="mt-3 text-sm">If an account uses that address, a link is on its way. It works once, for 30 minutes. Check the spam folder if it does not arrive.</p>
          : <form onSubmit={submit} className="mt-4 space-y-4" noValidate>
            <Field label="Email" htmlFor="f-email" error={error}><Input id="f-email" type="email" autoComplete="username" autoFocus value={email} onChange={(e) => setEmail(e.target.value)} /></Field>
            <Button type="submit" className="w-full" loading={busy} disabled={!email.includes("@")}>Send the link</Button>
          </form>}
        <p className="mt-5 text-sm"><Link to="/login" className="text-emerald underline">Back to sign in</Link></p>
      </Card>
    </div>
  );
}

export function ResetPasswordPage() {
  const navigate = useNavigate();
  // The token sits after '#', which browsers never send to a server.
  const [token] = useState(() => window.location.hash.slice(1));
  const [password, setPassword] = useState("");
  const [again, setAgain] = useState("");
  const [error, setError] = useState<string>();
  const [busy, setBusy] = useState(false);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    const check = passwordSchema.safeParse(password);
    if (!check.success) return setError(check.error.issues[0].message);
    if (password !== again) return setError("Passwords do not match");
    setBusy(true);
    try {
      await api.post("/auth/reset-password", { token, newPassword: password });
      toast.success("Password changed. Sign in with the new one.");
      navigate("/login", { replace: true });
    } catch (x) {
      setError(problem(x));
    } finally {
      setBusy(false);
    }
  };
  return (
    <div className="flex min-h-screen items-center justify-center p-6">
      <Card className="w-full max-w-md p-6">
        <h1 className="text-lg font-semibold text-primary">Choose a new password</h1>
        {!token ? <p className="mt-3 text-sm">This link is not complete. <Link to="/forgot-password" className="text-emerald underline">Ask for a new one</Link>.</p>
          : <form onSubmit={submit} className="mt-4 space-y-4" noValidate>
            <Field label="New password" htmlFor="r-new" hint="12+ characters with upper-case, lower-case and a digit"><Input id="r-new" type="password" autoComplete="new-password" autoFocus value={password} onChange={(e) => setPassword(e.target.value)} /></Field>
            <Field label="Repeat it" htmlFor="r-again" error={error}><Input id="r-again" type="password" autoComplete="new-password" value={again} onChange={(e) => setAgain(e.target.value)} /></Field>
            <Button type="submit" className="w-full" loading={busy}>Save password</Button>
          </form>}
      </Card>
    </div>
  );
}
