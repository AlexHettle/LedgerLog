import { createContext, useContext } from "react";
import { useQuery } from "@tanstack/react-query";

export type Role = "ADMIN" | "OPERATOR" | "VIEWER";
export type Session = {
  username: string;
  memberships: { organizationId: string; role: Role }[];
};
export type Scope = { org: string; role: Role; username: string };
export const Workspace = createContext<Scope | null>(null);
export function useScope() {
  const value = useContext(Workspace);
  if (!value) throw Error("No active workspace");
  return value;
}

export class ApiError extends Error {
  constructor(
    public status: number,
    message: string,
  ) {
    super(message);
  }
}
export async function api<T>(
  path: string,
  org?: string,
  method = "GET",
  body?: unknown,
): Promise<T> {
  const headers: Record<string, string> = {};
  if (org) headers["X-Organization-Id"] = org;
  if (method !== "GET") {
    const csrf = await api<{ headerName: string; token: string }>("/auth/csrf");
    headers[csrf.headerName] = csrf.token;
    if (body !== undefined)
      headers["Content-Type"] =
        body instanceof URLSearchParams
          ? "application/x-www-form-urlencoded"
          : "application/json";
  }
  const response = await fetch("/api/v1" + path, {
    method,
    headers,
    credentials: "same-origin",
    body:
      body === undefined
        ? undefined
        : body instanceof URLSearchParams
          ? body
          : JSON.stringify(body),
  });
  if (!response.ok) {
    if (
      response.status === 401 &&
      path !== "/auth/me" &&
      path !== "/auth/login"
    )
      window.dispatchEvent(new Event("session-expired"));
    const problem = await response.json().catch(() => ({}));
    throw new ApiError(
      response.status,
      problem.message || "Request failed (" + response.status + ")",
    );
  }
  if (response.status === 204 || response.headers.get("content-length") === "0")
    return undefined as T;
  const text = await response.text();
  return text ? JSON.parse(text) : (undefined as T);
}
export function useRead<T>(path: string, enabled = true) {
  const { org } = useScope();
  return useQuery({
    queryKey: ["workspace", org, path],
    queryFn: () => api<T>(path, org),
    enabled,
  });
}
export function stamp(value: number | string | null | undefined) {
  return value == null
    ? "—"
    : new Date(value).toLocaleString(undefined, {
        dateStyle: "medium",
        timeStyle: "medium",
      });
}
export function short(hash?: string | null) {
  return hash && hash.length > 19
    ? hash.slice(0, 9) + "…" + hash.slice(-7)
    : hash || "—";
}
export function human(value: string) {
  return value.replaceAll("_", " ").toLowerCase();
}
export const fmt = (n: number) => new Intl.NumberFormat().format(n);

export type Scan = {
  jobId: string;
  kind: string;
  outcome: string;
  startMs: number;
  endMs: number;
  fromSeq: number;
  boundarySeq: number;
  checkedCount: number;
  revokedCount: number;
  failureSeq: number | null;
  evidence: string;
  registryVersion: number | null;
  registryDigest: string | null;
  checkpointDigest: string | null;
};
export type LogRow = {
  id: string;
  sourceTime: string;
  ingestedAt: string;
  event: string;
  level: string;
  applicationId: string;
  streamId: string;
  streamPk: string;
  sequenceNo: number;
  recordHash: string;
  previousHash: string;
  integrity: string;
  scanMs: number | null;
  fromSeq: number | null;
  boundarySeq: number | null;
};
export type Neighbor = Pick<
  LogRow,
  "id" | "sequenceNo" | "recordHash" | "previousHash" | "event"
>;
export type Detail = LogRow & {
  organizationId: string;
  keyId: string;
  canonicalBase64: string;
  canonicalText: string;
  signature: string;
  projectedPayload: string;
  neighbors: Neighbor[];
};
export type Finding = {
  id: string;
  applicationId: string;
  streamId: string;
  category: string;
  severity: string;
  status: string;
  sequenceNo: number | null;
  recordId: string | null;
  evidence: string;
  firstMs: number;
  lastMs: number;
  observations: number;
  clearedMs: number | null;
  history?: {
    changedMs: number;
    username: string;
    note: string;
    status: string;
  }[];
};
export type Job = {
  id: string;
  applicationId: string;
  streamId: string;
  kind: string;
  state: string;
  createdMs: number;
  progressSeq: number;
  attempts: number;
  lastError: string | null;
  result?: Scan | null;
};
export type Stream = {
  id: string;
  applicationId: string;
  streamId: string;
  sequenceNo: number;
};
export type App = { id: string; applicationId: string; enabled: boolean };
export type AppStream = {
  id: string;
  streamId: string;
  sequence: number;
  headHash: string;
};
export type Schedule = { incrementalMs: number; fullMs: number };
