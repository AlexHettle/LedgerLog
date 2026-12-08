import assert from "node:assert/strict";
import test from "node:test";

const frontend = "http://frontend:8080";
function request(path) {
  return fetch(new URL(path, frontend), { signal: AbortSignal.timeout(10000) });
}

test("Nginx serves the application and its bundled JavaScript", async () => {
  const page = await request("/");
  assert.equal(page.status, 200);
  const html = await page.text();
  assert.match(html, /<title>LedgerLog/);
  const script = html.match(/<script\b[^>]*\bsrc="([^"]+)"/);
  assert.ok(script, "missing frontend entry point");
  const asset = await request(script[1]);
  assert.equal(asset.status, 200);
  assert.match(asset.headers.get("content-type"), /javascript/);
});

test("proxied readiness reaches the migrated database and S3 bucket", async () => {
  const response = await request("/api/v1/health");
  assert.equal(response.status, 200);
  assert.equal((await response.json()).status, "UP");
});

if (process.env.LEDGERLOG_FORCE_FAILURE === "1") {
  test("deliberate failure verifies the runner exit code", () => {
    assert.fail("Requested negative control");
  });
}
