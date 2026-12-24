import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { beforeEach, expect, it, vi } from "vitest";
import { api } from "@/lib/api";
import { TeamPage } from "./TeamPage";

vi.mock("@/lib/auth", () => ({ useAuth: () => ({ can: () => true }) }));
vi.mock("@/components/client-select", () => ({ ClientSelect: () => null }));

const finding = (ref: string, specialist: string, severity: string, more = {}) => ({ id: ref, ref, specialist, severity, title: `Title ${ref}`, detail: `Detail ${ref}`, evidence: [{ what: "Bill 7", date: "2026-07-05", amount: "1500.00" }], affects: {}, link: "/tax", decision: "OPEN", decisionNote: null, decidedBy: null, workItemId: null, mayDismiss: false, ...more });
const run = {
  id: "r1", clientId: "c1", clientName: "Acme", question: null, from: "2026-04-01", to: "2026-12-01", status: "PARTIAL", useAi: true, step: null, error: null, createdBy: "Asha", createdAt: "2026-12-01T10:00:00Z", finishedAt: "2026-12-01T10:01:00Z", inputTokens: 10, outputTokens: 5,
  checked: [{ specialist: "GST", name: "Returns on time", result: "NOT_CHECKED", note: "A tax expert must approve the rule first" }],
  conclusion: { order: ["G1", "A1"], byAi: true, text: "Fix cash first.", disagreements: [{ ref: "A1", text: "GST sees it differently" }], askPerson: [], unsupported: ["7,77,777"] },
  findings: [finding("A1", "ACCOUNTING", "MEDIUM", { affects: { GST: "Credit may be taken twice" }, mayDismiss: true }), finding("G1", "GST", "HIGH")],
  messages: [{ round: 1, author: "INCOME_TAX", ok: false, body: { problem: "The assistant is busy." }, sent: "facts", model: null }],
};
const wrap = (url: string) => render(<QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}><MemoryRouter initialEntries={[url]}><TeamPage /></MemoryRouter></QueryClientProvider>);

beforeEach(() => {
  vi.spyOn(api, "get").mockImplementation(async (path: string) => (path === "/team/status" ? { aiAvailable: false, aiEnabled: false, aiRunsLeftToday: 20 } : path.startsWith("/team/runs?") ? [{ id: "r1", createdAt: run.createdAt }] : path === "/team/runs/r1" ? run : []) as never);
});

it("shows the order, the hand-offs, the gaps and what cannot be trusted", async () => {
  wrap("/team?clientId=c1");
  expect(await screen.findByText("Fix cash first.")).toBeTruthy();
  expect(screen.getAllByText(/^Title /).map((e) => e.textContent)).toEqual(["Title G1", "Title A1"]);
  expect(screen.getByText(/GST sees it differently/)).toBeTruthy();
  expect(screen.getByRole("note").textContent).toContain("7,77,777 is not in the records");
  expect(within(screen.getByRole("region", { name: "GST specialist" })).getByText(/Credit may be taken twice/)).toBeTruthy();
  expect(within(screen.getByRole("region", { name: "GST specialist" })).getByText(/not checked/)).toBeTruthy();
  expect(screen.getByText(/The assistant is busy/)).toBeTruthy();
  expect(screen.getAllByRole("button", { name: "Dismiss" })).toHaveLength(1); // an urgent one needs a partner
  expect(screen.queryByLabelText("Question for the team (optional)")).toBeNull();
});

it("will not dismiss without a reason", async () => {
  const post = vi.spyOn(api, "post").mockResolvedValue(run as never);
  wrap("/team?clientId=c1");
  fireEvent.click(await screen.findByRole("button", { name: "Dismiss" }));
  fireEvent.click(screen.getByRole("button", { name: "Dismiss finding" }));
  expect(await screen.findByText("Required")).toBeTruthy();
  expect(post).not.toHaveBeenCalled();
});
