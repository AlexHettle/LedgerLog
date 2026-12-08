import { useState, type ReactNode } from "react";
import { useQueryClient } from "@tanstack/react-query";
import {
  AlertCircle,
  ArrowRight,
  CircleDot,
  Inbox,
  LoaderCircle,
} from "lucide-react";
import { Link } from "react-router-dom";
import { api, human, stamp, useScope, type Scan } from "./console";

export function ErrorLine({ error }: { error: unknown }) {
  return error ? (
    <div className="error" role="alert">
      <AlertCircle size={16} />
      {error instanceof Error ? error.message : String(error)}
    </div>
  ) : null;
}
export function Loading() {
  return (
    <p className="loading" role="status">
      <LoaderCircle size={16} /> Loading…
    </p>
  );
}
export function Empty({ children }: { children: ReactNode }) {
  return (
    <div className="empty">
      <Inbox size={22} />
      <span>{children}</span>
    </div>
  );
}
export function Badge({ value }: { value: string }) {
  const tone = ["VERIFIED", "COMPLETED", "INFO", "ENABLED", "CLOSED"].includes(
    value,
  )
    ? "green"
    : ["ERROR", "FATAL", "CRITICAL", "FAILED"].includes(value)
      ? "red"
      : ["WARN", "RUNNING", "RETRYING", "OPEN", "INVESTIGATING"].includes(value)
        ? "amber"
        : "neutral";
  return <span className={"badge " + tone}>{human(value)}</span>;
}
export function PageHeading({
  title,
  children,
}: {
  title: string;
  children?: ReactNode;
}) {
  return (
    <div className="page-heading">
      <h1>{title}</h1>
      <div className="actions">{children}</div>
    </div>
  );
}
export function Panel({
  title,
  link,
  children,
}: {
  title: string;
  link?: string;
  children: ReactNode;
}) {
  return (
    <section className="panel">
      <header>
        <h2>{title}</h2>
        {link && (
          <Link
            className="iconlink"
            aria-label={"View " + title.toLowerCase()}
            to={link}
          >
            <ArrowRight size={17} />
          </Link>
        )}
      </header>
      {children}
    </section>
  );
}
export function ScanScope({
  scan,
}: {
  scan: Pick<Scan, "fromSeq" | "boundarySeq" | "endMs">;
}) {
  return (
    <span className="sub">
      {scan.boundarySeq === 0
        ? "Empty range"
        : "Seq " + scan.fromSeq + "–" + scan.boundarySeq}{" "}
      · {stamp(scan.endMs)}
    </span>
  );
}
export function IntegrityMark({
  outcome,
  scan,
}: {
  outcome: string;
  scan?: Pick<Scan, "fromSeq" | "boundarySeq" | "endMs"> | null;
}) {
  return (
    <span className="stack">
      <Badge value={outcome} />
      {scan && <ScanScope scan={scan} />}
    </span>
  );
}
export function useAction() {
  const { org } = useScope(),
    cache = useQueryClient();
  const [notice, setNotice] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>();
  async function act<T>(
    path: string,
    method: string,
    body?: unknown,
    message = "Saved",
  ): Promise<T | undefined> {
    setNotice("");
    setError(undefined);
    setBusy(true);
    try {
      const value = await api<T>(path, org, method, body);
      const workspace = { queryKey: ["workspace", org] };
      // An initial GET may have started before the write and still contain the old list.
      await cache.cancelQueries(workspace);
      await cache.invalidateQueries(workspace);
      setNotice(message);
      return value;
    } catch (failure) {
      setError(failure);
      return undefined;
    } finally {
      setBusy(false);
    }
  }
  return {
    act,
    busy,
    feedback: (
      <>
        <ErrorLine error={error} />
        {notice && (
          <p className="notice" role="status">
            <CircleDot size={14} />
            {notice}
          </p>
        )}
      </>
    ),
  };
}
export function Field({
  name,
  children,
}: {
  name: string;
  children: ReactNode;
}) {
  return (
    <label className="field">
      <span>{name}</span>
      {children}
    </label>
  );
}
export function values(form: HTMLFormElement) {
  return Object.fromEntries(new FormData(form).entries()) as Record<
    string,
    string
  >;
}
