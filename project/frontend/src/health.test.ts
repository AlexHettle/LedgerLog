import { afterEach, expect, it, vi } from "vitest";
import { readHealth } from "./health";

afterEach(() => vi.unstubAllGlobals());

it.each([
  [200, "UP", true],
  [503, "DOWN", false],
  [200, "UNKNOWN", false],
])("interprets HTTP %s with status %s", async (code, status, expected) => {
  vi.stubGlobal("fetch", vi.fn().mockResolvedValue(Response.json({ status }, { status: Number(code) })));
  await expect(readHealth(new AbortController().signal)).resolves.toBe(expected);
});
