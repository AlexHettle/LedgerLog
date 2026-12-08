export async function readHealth(signal: AbortSignal): Promise<boolean> {
  const response = await fetch("/api/v1/health", { signal, cache: "no-store" });
  return response.ok && (await response.json()).status === "UP";
}
