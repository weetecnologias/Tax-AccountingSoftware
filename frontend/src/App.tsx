import { lazy, Suspense, type ComponentType, type ReactNode } from "react";
import { Navigate, Route, Routes, useLocation } from "react-router-dom";
import { EmptyState } from "@/components/common";
import { AppLayout } from "@/layouts/AppLayout";
import { useAuth } from "@/lib/auth";
import { LoginPage } from "@/pages/auth/LoginPage";
import { PageBoundary } from "@/components/page-boundary";

/** Each page is downloaded when it is first opened. */
function page<K extends string>(load: () => Promise<{ [P in K]: ComponentType }>, name: K) {
  return lazy(async () => ({ default: (await load())[name] as ComponentType }));
}
const AccountingPage = page(() => import("@/pages/accounting/AccountingPage"), "AccountingPage");
const BankStatementPage = page(() => import("@/pages/accounting/BankStatementPage"), "BankStatementPage");
const InvoicePage = page(() => import("@/pages/accounting/InvoicePage"), "InvoicePage");
const JournalPage = page(() => import("@/pages/accounting/JournalPage"), "JournalPage");
const AuditLogPage = page(() => import("@/pages/audit/AuditLogPage"), "AuditLogPage");
const ChangePasswordPage = page(() => import("@/pages/auth/ChangePasswordPage"), "ChangePasswordPage");
const ClientDetailPage = page(() => import("@/pages/clients/ClientDetailPage"), "ClientDetailPage");
const ClientFormPage = page(() => import("@/pages/clients/ClientFormPage"), "ClientFormPage");
const ClientsPage = page(() => import("@/pages/clients/ClientsPage"), "ClientsPage");
const DashboardPage = page(() => import("@/pages/dashboard/DashboardPage"), "DashboardPage");
const TeamPage = page(() => import("@/pages/assistant/TeamPage"), "TeamPage");
const AssistantPage = page(() => import("@/pages/assistant/AssistantPage"), "AssistantPage");
const DocumentsPage = page(() => import("@/pages/documents/DocumentsPage"), "DocumentsPage");
const FirmsPage = page(() => import("@/pages/platform/FirmsPage"), "FirmsPage");
const PortalPage = page(() => import("@/pages/portal/PortalPage"), "PortalPage");
const TaxRulePage = page(() => import("@/pages/rules/TaxRulePage"), "TaxRulePage");
const TaxRulesPage = page(() => import("@/pages/rules/TaxRulesPage"), "TaxRulesPage");
const SettingsPage = page(() => import("@/pages/settings/SettingsPage"), "SettingsPage");
const NoticePage = page(() => import("@/pages/tax/NoticePage"), "NoticePage");
const ReturnPage = page(() => import("@/pages/tax/ReturnPage"), "ReturnPage");
const TaxPage = page(() => import("@/pages/tax/TaxPage"), "TaxPage");
const CompliancePage = page(() => import("@/pages/work/CompliancePage"), "CompliancePage");
const AccountPage = page(() => import("@/pages/auth/AccountPage"), "AccountPage");
const ForgotPasswordPage = page(() => import("@/pages/auth/ResetPages"), "ForgotPasswordPage");
const ResetPasswordPage = page(() => import("@/pages/auth/ResetPages"), "ResetPasswordPage");

const Loading = () => <div className="flex min-h-64 items-center justify-center text-sm text-muted" role="status">Loading…</div>;

function RequireAuth({ children }: { children: ReactNode }) {
  const { user, ready } = useAuth();
  const location = useLocation();
  if (!ready) {
    return (
      <div className="flex min-h-screen items-center justify-center text-sm text-muted" role="status">
        Loading…
      </div>
    );
  }
  if (!user) return <Navigate to="/login" replace state={{ from: location.pathname }} />;
  if (user.mustChangePassword && location.pathname !== "/change-password") {
    return <Navigate to="/change-password" replace />;
  }
  if (user.mfaSetupRequired && !user.mustChangePassword && location.pathname !== "/account") return <Navigate to="/account" replace />;
  return <>{children}</>;
}

/** Any one of the listed permissions opens the page. */
function RequirePermission({ permission, children }: { permission: string | string[]; children: ReactNode }) {
  const { can } = useAuth();
  if (![permission].flat().some(can)) {
    return <EmptyState title="No access" description="You do not have permission to view this page." />;
  }
  return <>{children}</>;
}

const RULES = ["DASHBOARD_READ", "TAX_RULES_WRITE", "TAX_RULES_APPROVE"];

/** A tax expert may hold only the rulebook permissions, so their first page is the rulebook. */
function Home() {
  const { can } = useAuth();
  return !can("DASHBOARD_READ") && RULES.some(can) ? <Navigate to="/tax-rules" replace /> : <RequirePermission permission="DASHBOARD_READ"><DashboardPage /></RequirePermission>;
}

/** A client login has one page of its own; none of the firm's pages exist for it. */
function Shell() {
  return useAuth().can("PORTAL_ACCESS") ? <PageBoundary><PortalPage /></PageBoundary> : <AppLayout />;
}

export function App() {
  return (
    <Suspense fallback={<Loading />}>
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route path="/forgot-password" element={<ForgotPasswordPage />} />
      <Route path="/reset-password" element={<ResetPasswordPage />} />
      <Route path="/account" element={<RequireAuth><PageBoundary><AccountPage /></PageBoundary></RequireAuth>} />
      <Route path="/change-password" element={<RequireAuth><ChangePasswordPage /></RequireAuth>} />
      <Route element={<RequireAuth><Shell /></RequireAuth>}>
        <Route index element={<Home />} />
        <Route path="clients" element={<RequirePermission permission="CLIENT_READ"><ClientsPage /></RequirePermission>} />
        <Route path="clients/new" element={<RequirePermission permission="CLIENT_WRITE"><ClientFormPage /></RequirePermission>} />
        <Route path="clients/:id" element={<RequirePermission permission="CLIENT_READ"><ClientDetailPage /></RequirePermission>} />
        <Route path="clients/:id/edit" element={<RequirePermission permission="CLIENT_WRITE"><ClientFormPage /></RequirePermission>} />
        <Route path="documents" element={<RequirePermission permission="DOCUMENT_READ"><DocumentsPage /></RequirePermission>} />
        <Route path="accounting" element={<RequirePermission permission="ACCOUNTING_READ"><AccountingPage /></RequirePermission>} />
        <Route path="accounting/journals/new" element={<RequirePermission permission="ACCOUNTING_WRITE"><JournalPage /></RequirePermission>} />
        <Route path="accounting/journals/:id" element={<RequirePermission permission="ACCOUNTING_READ"><JournalPage key="view" /></RequirePermission>} />
        <Route path="accounting/invoices/new" element={<RequirePermission permission="ACCOUNTING_WRITE"><InvoicePage /></RequirePermission>} />
        <Route path="accounting/invoices/:id" element={<RequirePermission permission="ACCOUNTING_READ"><InvoicePage /></RequirePermission>} />
        <Route path="accounting/bank/:id" element={<RequirePermission permission="ACCOUNTING_READ"><BankStatementPage /></RequirePermission>} />
        <Route path="compliance" element={<RequirePermission permission="WORK_READ"><CompliancePage /></RequirePermission>} />
        <Route path="tax" element={<RequirePermission permission="TAX_READ"><TaxPage /></RequirePermission>} />
        <Route path="returns/:id" element={<RequirePermission permission="TAX_READ"><ReturnPage /></RequirePermission>} />
        <Route path="notices/:id" element={<RequirePermission permission="TAX_READ"><NoticePage /></RequirePermission>} />
        <Route path="tax-rules" element={<RequirePermission permission={RULES}><TaxRulesPage /></RequirePermission>} />
        <Route path="tax-rules/:id" element={<RequirePermission permission={RULES}><TaxRulePage /></RequirePermission>} />
        <Route path="team" element={<RequirePermission permission="ACCOUNTING_READ"><RequirePermission permission="TAX_READ"><TeamPage /></RequirePermission></RequirePermission>} />
        <Route path="assistant" element={<RequirePermission permission="ACCOUNTING_READ"><AssistantPage /></RequirePermission>} />
        <Route path="firms" element={<RequirePermission permission="PLATFORM_FIRMS"><FirmsPage /></RequirePermission>} />
        <Route path="audit" element={<RequirePermission permission="AUDIT_READ"><AuditLogPage /></RequirePermission>} />
        <Route path="settings" element={<RequirePermission permission="USER_READ"><SettingsPage /></RequirePermission>} />
        <Route path="*" element={<EmptyState title="Page not found" description="Check the address and try again." />} />
      </Route>
    </Routes>
    </Suspense>
  );
}
