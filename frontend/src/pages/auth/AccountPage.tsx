import { KeyRound, ShieldCheck } from "lucide-react";
import { QRCodeSVG } from "qrcode.react";
import { useState, type ReactNode } from "react";
import { useQuery } from "@tanstack/react-query";
import { useNavigate } from "react-router-dom";
import { attempt, FormDialog } from "@/components/form-dialog";
import { Badge, Button, Card, CardHeader, Field, Input } from "@/components/ui";
import { api, ApiError } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import type { Me, TokenResponse } from "@/types/api";

type Setup = { secret: string; otpauthUri: string };

/** One's own sign-in settings. It is the only page that opens while the firm still waits for two-step sign-in. */
export function AccountPage() {
  const { user, logout, setSession, setMe } = useAuth();
  const navigate = useNavigate();
  const options = useQuery({ queryKey: ["auth-options"], queryFn: () => api.get<{ email: boolean }>("/auth/options") });
  const [dialog, setDialog] = useState<"begin" | "off" | null>(null);
  const [setup, setSetup] = useState<Setup | null>(null);
  const [codes, setCodes] = useState<string[] | null>(null);
  const [session, setPending] = useState<TokenResponse | null>(null);
  if (!user) return null;
  const forced = user.mfaSetupRequired;

  return (
    <div className="mx-auto max-w-2xl space-y-5 p-6">
      <div className="flex items-center justify-between gap-3">
        <div><h1 className="text-xl font-semibold text-primary">My account</h1><p className="text-sm text-muted">{user.fullName} · {user.email}</p></div>
        {forced ? <Button variant="secondary" onClick={() => logout().then(() => navigate("/login"))}>Sign out</Button>
          : !codes && <Button variant="secondary" onClick={() => navigate("/")}>Back</Button>}
      </div>
      {forced && !codes && <p role="alert" className="rounded-md border border-warning/40 bg-warning-soft p-3 text-sm">Your firm requires two-step sign-in for your role. Set it up to continue.</p>}

      <Card>
        <CardHeader title="Two-step sign-in" description="After your password, you enter a 6-digit code from an authenticator app on your phone."
          actions={user.mfaEnabled ? <Badge tone="success">On</Badge> : <Badge tone="warning">Off</Badge>} />
        <div className="p-5 text-sm">
          {codes ? <RecoveryCodes codes={codes} onDone={() => { setCodes(null); if (session) setSession(session); if (forced) navigate("/", { replace: true }); }} />
            : setup ? <Confirm setup={setup} onCancel={() => setSetup(null)} onDone={(c, s) => { setCodes(c); setPending(s); setSetup(null); }} />
            : user.mfaEnabled ? <Button variant="secondary" onClick={() => setDialog("off")}>Turn off</Button>
            : <Button onClick={() => setDialog("begin")}><ShieldCheck className="h-4 w-4" /> Set up</Button>}
        </div>
      </Card>

      {!forced && !codes && <>
        <Card>
          <CardHeader title="Email alerts" description="At most one email an hour, saying only that something waits for you. Client details are never put in the email." />
          <div className="p-5 text-sm">
            {options.data?.email ? <label className="flex items-center gap-2"><input type="checkbox" className="h-4 w-4 accent-emerald" checked={user.emailAlerts}
              onChange={(e) => attempt(async () => setMe(await api.post<Me>("/auth/alerts", { email: e.target.checked })), "Saved")} /> Email me when I have a new notification</label>
              : <p className="text-muted">Email is not set up on this server.</p>}
          </div>
        </Card>
        <Card>
          <CardHeader title="Password" description="Changing it signs out your other devices." />
          <div className="p-5"><Button variant="secondary" onClick={() => navigate("/change-password")}><KeyRound className="h-4 w-4" /> Change password</Button></div>
        </Card>
      </>}

      {dialog === "begin" && <FormDialog title="Set up two-step sign-in" description="Confirm it is you first." submitLabel="Continue"
        fields={[{ name: "password", label: "Your password", type: "password", required: true }]} onClose={() => setDialog(null)}
        onSubmit={async (v) => setSetup(await api.post<Setup>("/auth/mfa/begin", v))} />}
      {dialog === "off" && <FormDialog title="Turn off two-step sign-in" description="Your account will be protected by the password alone." submitLabel="Turn off" tone="danger"
        fields={[{ name: "password", label: "Your password", type: "password", required: true }, { name: "code", label: "Code from the app, or a recovery code", required: true, max: 20 }]}
        onClose={() => setDialog(null)} onSubmit={async (v) => setMe(await api.post<Me>("/auth/mfa/disable", v))} />}
    </div>
  );
}

function Confirm({ setup, onCancel, onDone }: { setup: Setup; onCancel: () => void; onDone: (codes: string[], session: TokenResponse) => void }) {
  const [code, setCode] = useState("");
  const [error, setError] = useState<string>();
  const [busy, setBusy] = useState(false);
  const confirm = async () => {
    setBusy(true);
    try {
      const r = await api.post<{ recoveryCodes: string[]; session: TokenResponse }>("/auth/mfa/confirm", { code });
      onDone(r.recoveryCodes, r.session);
    } catch (e) {
      setError(e instanceof ApiError ? (e.fieldErrors[0]?.message ?? e.message) : "Could not check the code. Try again.");
    } finally {
      setBusy(false);
    }
  };
  return (
    <form className="grid gap-5 sm:grid-cols-[auto_1fr]" onSubmit={(e) => { e.preventDefault(); void confirm(); }}>
      <div className="rounded-md border border-line bg-white p-3"><QRCodeSVG value={setup.otpauthUri} size={168} title="Set-up code for your authenticator app" /></div>
      <div className="space-y-4">
        <Step n={1}>Open an authenticator app (Google Authenticator, Microsoft Authenticator or similar) and scan the square.</Step>
        <p className="text-xs text-muted">Cannot scan? Type this key: <span className="font-mono break-all text-ink">{setup.secret.match(/.{4}/g)?.join(" ")}</span></p>
        <Step n={2}>Enter the 6-digit code the app shows.</Step>
        <Field label="Code" htmlFor="mfa-code" error={error}><Input id="mfa-code" value={code} onChange={(e) => { setCode(e.target.value); setError(undefined); }} inputMode="numeric" autoComplete="one-time-code" maxLength={7} className="max-w-40 font-mono" autoFocus /></Field>
        <div className="flex gap-2"><Button type="submit" loading={busy} disabled={code.replace(/\s/g, "").length !== 6}>Turn on</Button><Button variant="secondary" onClick={onCancel}>Cancel</Button></div>
      </div>
    </form>
  );
}

const Step = ({ n, children }: { n: number; children: ReactNode }) => <p><span className="font-semibold text-primary">{n}.</span> {children}</p>;

function RecoveryCodes({ codes, onDone }: { codes: string[]; onDone: () => void }) {
  const [saved, setSaved] = useState(false);
  return (
    <div className="space-y-4">
      <p>Two-step sign-in is on. Keep these recovery codes somewhere safe, away from your phone. Each one signs you in once if you lose the phone. <strong>They are not shown again.</strong></p>
      <ul className="grid grid-cols-2 gap-x-6 gap-y-1 rounded-md bg-page p-4 font-mono">{codes.map((c) => <li key={c}>{c}</li>)}</ul>
      <label className="flex items-center gap-2"><input type="checkbox" className="h-4 w-4 accent-emerald" checked={saved} onChange={(e) => setSaved(e.target.checked)} /> I have saved these codes</label>
      <Button disabled={!saved} onClick={onDone}>Done</Button>
    </div>
  );
}
