import type { ReactNode } from "react";
import { Navigate, Route, Routes, useLocation } from "react-router-dom";
import { EmptyState } from "@/components/common";
import { AppLayout } from "@/layouts/AppLayout";
import { useAuth } from "@/lib/auth";
import { AccountingPage } from "@/pages/accounting/AccountingPage";
import { BankStatementPage } from "@/pages/accounting/BankStatementPage";
import { InvoicePage } from "@/pages/accounting/InvoicePage";
import { JournalPage } from "@/pages/accounting/JournalPage";
import { AuditLogPage } from "@/pages/audit/AuditLogPage";
import { ChangePasswordPage } from "@/pages/auth/ChangePasswordPage";
import { LoginPage } from "@/pages/auth/LoginPage";
import { ClientDetailPage } from "@/pages/clients/ClientDetailPage";
import { ClientFormPage } from "@/pages/clients/ClientFormPage";
import { ClientsPage } from "@/pages/clients/ClientsPage";
import { DashboardPage } from "@/pages/dashboard/DashboardPage";
import { PageBoundary } from "@/components/page-boundary";
import { AssistantPage } from "@/pages/assistant/AssistantPage";
import { DocumentsPage } from "@/pages/documents/DocumentsPage";
import { FirmsPage } from "@/pages/platform/FirmsPage";
import { PortalPage } from "@/pages/portal/PortalPage";
import { TaxRulePage } from "@/pages/rules/TaxRulePage";
import { TaxRulesPage } from "@/pages/rules/TaxRulesPage";
import { SettingsPage } from "@/pages/settings/SettingsPage";
import { NoticePage } from "@/pages/tax/NoticePage";
import { ReturnPage } from "@/pages/tax/ReturnPage";
import { TaxPage } from "@/pages/tax/TaxPage";
import { CompliancePage } from "@/pages/work/CompliancePage";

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
    <Routes>
      <Route path="/login" element={<LoginPage />} />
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
        <Route path="assistant" element={<RequirePermission permission="ACCOUNTING_READ"><AssistantPage /></RequirePermission>} />
        <Route path="firms" element={<RequirePermission permission="PLATFORM_FIRMS"><FirmsPage /></RequirePermission>} />
        <Route path="audit" element={<RequirePermission permission="AUDIT_READ"><AuditLogPage /></RequirePermission>} />
        <Route path="settings" element={<RequirePermission permission="USER_READ"><SettingsPage /></RequirePermission>} />
        <Route path="*" element={<EmptyState title="Page not found" description="Check the address and try again." />} />
      </Route>
    </Routes>
  );
}
