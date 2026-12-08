import { expect, test } from "@playwright/test";
import { createHash, generateKeyPairSync, randomUUID, sign } from "node:crypto";
import { readFileSync } from "node:fs";

test("register, deliver, reconnect, verify and investigate through the console", async ({
  page,
  request,
}) => {
  const password = readFileSync(
    "/run/test-bootstrap/bootstrap.password",
    "utf8",
  ).trim();
  const app = "browser-" + randomUUID();
  const keys = generateKeyPairSync("ed25519");
  await page.addInitScript(() => {
    const Original = window.EventSource;
    window.EventSource = class extends Original {
      constructor(url: string | URL, options?: EventSourceInit) {
        super(url, options);
        window.addEventListener(
          "interrupt-test-stream",
          () => {
            this.close();
            this.dispatchEvent(new Event("error"));
          },
          { once: true },
        );
      }
    };
  });
  await page.goto("/");
  await page.getByLabel("Username").fill(process.env.LEDGERLOG_SUITE_SCOPE ?? "admin");
  await page.getByLabel("Password").fill(password);
  await page.getByRole("button", { name: "Sign in" }).click();
  await expect(
    page.getByRole("heading", { name: "Workspace overview" }),
  ).toBeVisible();
  const nav = page.getByRole("navigation");
  // Hold the old list across registration. The post-write read must return the new application.
  let releaseList!: () => void;
  const holdList = new Promise<void>(resolve => { releaseList = resolve; });
  let receivedList!: () => void;
  const capturedList = new Promise<void>(resolve => { receivedList = resolve; });
  await page.route("**/api/v1/applications", async route => {
    const prior = await route.fetch();
    receivedList();
    await holdList;
    await route.fulfill({response:prior});
  }, {times:1});
  await nav.getByText("Applications").click();
  await capturedList;
  await page.getByLabel("Application ID", { exact: true }).fill(app);
  await page.getByRole("button", { name: "Register application" }).click();
  try {
    await expect(page.getByLabel("Manage application").locator("option:checked")).toHaveText(app);
  } finally {
    releaseList();
  }
  await page.getByLabel("New stream ID").fill("orders");
  await page.getByRole("button", { name: "Add stream" }).click();
  await page.getByLabel("Key ID", { exact: true }).fill("k1");
  await page
    .getByLabel("Ed25519 public key")
    .fill(
      keys.publicKey.export({ type: "spki", format: "der" }).toString("base64"),
    );
  await page.getByRole("button", { name: "Register key" }).click();
  await expect(page.getByText("Signing key saved")).toBeVisible();
  await page.getByLabel("Authorized streams").selectOption("orders");
  await page.getByRole("button", { name: "Issue credential" }).click();
  const secret = await page.locator(".secret code").innerText();
  if (process.env.LEDGERLOG_FORCE_FAILURE === "1") {
    expect(false, "Deliberate browser assertion for the suite exit-code check").toBe(true);
  }
  await page.getByRole("button", { name: "Hide token" }).click();

  const deliver = async (
    sequence: number,
    previousHash: string,
    event: string,
    status = 201,
  ) => {
    const body = {
      schemaVersion: 1,
      id: randomUUID(),
      organizationId: process.env.LEDGERLOG_SUITE_SCOPE ?? "local",
      applicationId: app,
      streamId: "orders",
      sequence,
      previousHash,
      timestamp: new Date().toISOString(),
      keyId: "k1",
      level: "INFO",
      event,
      payload: { currency: "USD" },
    };
    const canonical = Buffer.from(
      JSON.stringify(body, Object.keys({ ...body, currency: 0 }).sort()),
    );
    const hash = createHash("sha256").update(canonical).digest("hex");
    const response = await request.post("/api/v1/logs", {
      headers: { Authorization: "Bearer " + secret },
      data: {
        ...body,
        hash,
        signature: sign(null, canonical, keys.privateKey).toString("base64"),
      },
    });
    expect(response.status(), "Signed delivery for sequence " + sequence).toBe(
      status,
    );
    return { id: body.id, hash };
  };
  await nav.getByText("Log explorer").click();
  await page.getByLabel("Application", { exact: true }).fill(app);
  await page.getByRole("button", { name: "Search", exact: true }).click();
  await expect(page.getByText("No records match these filters.")).toBeVisible();
  await expect(page.locator(".live-pill")).toHaveText("Live");
  const first = await deliver(1, "GENESIS", "PAYMENT_STARTED");
  await expect(
    page.getByRole("link", { name: "PAYMENT_STARTED" }),
  ).toBeVisible();
  await page.getByRole("button", { name: "Pause live updates" }).click();
  await expect(page.locator(".live-pill")).toHaveText("Paused");
  const second = await deliver(2, first.hash, "PAYMENT_SETTLED");
  await expect(page.getByRole("link", { name: "PAYMENT_SETTLED" })).toHaveCount(
    0,
  );
  await page.getByRole("button", { name: "Resume live updates" }).click();
  await expect(
    page.getByRole("link", { name: "PAYMENT_SETTLED" }),
  ).toBeVisible();
  await expect(page.locator(".live-pill")).toHaveText("Live");
  await page.evaluate(() =>
    window.dispatchEvent(new Event("interrupt-test-stream")),
  );
  await expect(page.locator(".live-pill")).toHaveText("Reconnecting");
  await deliver(3, second.hash, "PAYMENT_ARCHIVED");
  await expect(
    page.getByRole("link", { name: "PAYMENT_ARCHIVED" }),
  ).toBeVisible();
  await page.getByRole("button", { name: "Filters" }).click();
  await page.getByLabel("Payload contains").fill('{"currency":"USD"}');
  await page.getByLabel("Exact event").fill("PAYMENT_SETTLED");
  await page.getByRole("button", { name: "Search", exact: true }).click();
  await expect(page.locator("tbody tr")).toHaveCount(1);
  await page.getByRole("link", { name: "PAYMENT_SETTLED" }).click();
  await expect(
    page.getByRole("heading", { name: "Record evidence" }),
  ).toBeVisible();
  await expect(page.getByRole("link", { name: "Sequence 1" })).toBeVisible();
  await expect(page.locator("pre")).toContainText(second.hash);
  await page.getByRole("button", { name: "Canonical bytes" }).click();
  expect(
    Buffer.from(await page.locator("pre").innerText(), "base64").toString(),
  ).toContain(second.id);
  const unauthorized = await page.request.get("/api/v1/logs/" + second.id, {
    headers: { "X-Organization-Id": "unassigned" },
  });
  expect(unauthorized.status()).toBe(403);
  await page.goto("/logs?application=" + app + "&limit=1");
  await expect(page.getByRole("link", {name:"PAYMENT_ARCHIVED"})).toBeVisible();
  await page.getByRole("button", {name:"Next"}).click();
  await expect(page.getByRole("link", {name:"PAYMENT_SETTLED"})).toBeVisible();
  await page.getByRole("button", {name:"Previous"}).click();
  await expect(page.getByRole("link", {name:"PAYMENT_ARCHIVED"})).toBeVisible();
  await page.goto("/jobs?application=" + app + "&stream=orders");
  await expect(
    page.getByLabel("Stream to verify").locator("option:checked"),
  ).toHaveText(app + " / orders");
  await page.getByRole("button", { name: "Queue scan" }).click();
  const job = page
    .locator("section")
    .filter({ has: page.getByRole("heading", { name: "Job detail" }) });
  await expect(job.getByText("verified", { exact: true })).toBeVisible({
    timeout: 45000,
  });
  await expect(job).toContainText("Seq 1–3");
  await page.goto("/logs/" + second.id);
  const observed = page.locator("section").filter({has:page.getByRole("heading",{name:"Verification history"})});
  await expect(observed).toContainText("verified");
  await expect(observed).toContainText("Seq 1–3");
  await deliver(1, "GENESIS", "CONFLICTING_PAYMENT", 409);
  await nav.getByText("Integrity center").click();
  const finding = page.getByRole("row").filter({ hasText: app }).first();
  await finding.getByRole("button").click();
  await page.getByLabel("Investigation status").selectOption("ACKNOWLEDGED");
  await page
    .getByLabel("Investigation note")
    .fill("Confirmed duplicate sequence in the producer fixture.");
  await page.getByRole("button", { name: "Save investigation" }).click();
  await expect(
    page
      .getByText("Confirmed duplicate sequence in the producer fixture.", {
        exact: true,
      })
      .last(),
  ).toBeVisible();
  await nav.getByText("Overview").click();
  await expect(
    page.getByRole("heading", { name: "Ingestion rate" }),
  ).toBeVisible();
  await page.screenshot({ path: "browser-results/dashboard.png" });
  await nav.getByText("Applications").click();
  await page.getByLabel("Manage application").selectOption({label:app});
  const replacement = generateKeyPairSync("ed25519");
  await page.getByLabel("Key ID", {exact:true}).fill("k2");
  await page.getByLabel("Ed25519 public key").fill(replacement.publicKey.export({type:"spki",format:"der"}).toString("base64"));
  await page.getByRole("button", {name:"Rotate key"}).click();
  await expect(page.getByText("Registry version 2")).toBeVisible();
  const currentKey = page.locator(".list-row").filter({has:page.getByText("k2",{exact:true})});
  await currentKey.getByRole("button",{name:"Revoke key"}).click();
  await expect(page.getByText("Registry version 3")).toBeVisible();
  await page.getByRole("button", {name:"Revoke credential"}).click();
  await expect(page.getByText("Credential revoked",{exact:true})).toBeVisible();
  await deliver(1,"GENESIS","REVOKED_CREDENTIAL",401);
  await page.setViewportSize({ width: 390, height: 844 });
  await page.getByRole("button", { name: "Open navigation" }).click();
  await nav.getByText("Settings").click();
  await expect(page.getByLabel("Full interval")).toBeVisible();
  expect(
    await page.evaluate(() => document.documentElement.scrollWidth),
  ).toBeLessThanOrEqual(390);
  await page.getByRole("button", { name: "Open navigation" }).click();
  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page.getByRole("heading", { name: "Sign in" })).toBeVisible();
});
