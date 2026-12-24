import { defineConfig } from "@playwright/test";

/**
 * Walks through the running product in a browser. Needs an EMPTY installation: never point it at real data.
 * E2E_URL            address of the screens
 * E2E_ADMIN_PASSWORD first administrator's temporary password (TAXPILOT_ADMIN_PASSWORD of that installation)
 * E2E_CHANNEL        chrome or msedge to use an installed browser; empty uses Playwright's own
 */
export default defineConfig({
  testDir: "e2e",
  workers: 1, // the steps build on each other
  timeout: 60_000,
  expect: { timeout: 15_000 },
  reporter: process.env.CI ? [["list"], ["html", { open: "never" }]] : "list",
  use: {
    baseURL: process.env.E2E_URL ?? "http://localhost:8088",
    channel: process.env.E2E_CHANNEL || undefined,
    locale: "en-IN",
    timezoneId: "Asia/Kolkata",
    screenshot: "only-on-failure",
    trace: "retain-on-failure",
  },
});
