import { defineConfig } from "@playwright/test";

export default defineConfig({
  testDir: "./browser",
  workers: 1,
  timeout: 120000,
  expect: { timeout: 15000 },
  use: {
    baseURL: "http://frontend:8080",
    viewport: { width: 1440, height: 960 },
    trace: { mode: "retain-on-failure", screenshots: false, snapshots: false, sources: false },
  },
  outputDir: "browser-results/artifacts",
  reporter: [
    ["./browser/safe-reports.ts"], ["list"],
    ["junit", { outputFile: "browser-results/junit.xml" }],
    ["html", { outputFolder: "browser-results/html", open: "never" }],
  ],
});
