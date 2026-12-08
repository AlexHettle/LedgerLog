import { useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import {
  flexRender,
  getCoreRowModel,
  useReactTable,
  type ColumnDef,
} from "@tanstack/react-table";
import {
  ChevronLeft,
  ChevronRight,
  Filter,
  Pause,
  Play,
  Search,
} from "lucide-react";
import { fmt, stamp, useRead, type LogRow } from "./console";
import {
  Badge,
  Empty,
  ErrorLine,
  Field,
  IntegrityMark,
  Loading,
  PageHeading,
  values,
} from "./widgets";
import { useLive } from "./Live";

const columns: ColumnDef<LogRow>[] = [
  {
    header: "Event",
    accessorKey: "event",
    cell: ({ row: { original: r } }) => (
      <Link className="event" to={"/logs/" + r.id}>
        {r.event}
      </Link>
    ),
  },
  {
    header: "Source time",
    accessorKey: "sourceTime",
    cell: ({ row }) => stamp(row.original.sourceTime),
  },
  {
    header: "Application / stream",
    cell: ({ row: { original: r } }) => (
      <span className="stack">
        {r.applicationId}
        <small>{r.streamId}</small>
      </span>
    ),
  },
  {
    header: "Level",
    accessorKey: "level",
    cell: ({ row }) => <Badge value={row.original.level} />,
  },
  { header: "Sequence", accessorKey: "sequenceNo" },
  {
    header: "Last observation",
    cell: ({ row: { original: r } }) => (
      <IntegrityMark
        outcome={r.integrity}
        scan={
          r.scanMs == null
            ? null
            : {
                fromSeq: r.fromSeq!,
                boundarySeq: r.boundarySeq!,
                endMs: r.scanMs,
              }
        }
      />
    ),
  },
];
const integrityOptions = [
  "VERIFIED",
  "NOT_VERIFIED",
  "INCONCLUSIVE",
  "PROJECTION_MISMATCH",
  "HASH_MISMATCH",
  "INVALID_SIGNATURE",
  "BROKEN_CHAIN",
  "MISSING_RECORD",
  "UNKNOWN_KEY",
  "UNAUTHORIZED_KEY",
  "CHECKPOINT_MISMATCH",
  "INVALID_EVIDENCE",
];
export default function Explorer() {
  const [params, setParams] = useSearchParams(),
    [advanced, setAdvanced] = useState(() =>
      ["payload", "from", "to", "integrity", "stream", "event"].some((k) =>
        params.has(k),
      ),
    );
  const [previous, history] = useState<string[]>([]),
    live = useLive();
  const query = useRead<{ items: LogRow[]; nextCursor: string | null }>(
    "/logs?" + params.toString(),
  );
  const table = useReactTable({
    data: query.data?.items || [],
    columns,
    getCoreRowModel: getCoreRowModel(),
    manualPagination: true,
  });
  function dateInput(key: string) {
    const d = params.get(key);
    if (!d) return "";
    const time = new Date(d);
    return Number.isNaN(time.valueOf())
      ? ""
      : new Date(time.valueOf() - time.getTimezoneOffset() * 60000)
          .toISOString()
          .slice(0, 19);
  }
  return (
    <>
      <PageHeading title="Log explorer">
        <button onClick={live.toggle}>
          {live.paused ? <Play size={15} /> : <Pause size={15} />}{" "}
          {live.paused ? "Resume live updates" : "Pause live updates"}
        </button>
      </PageHeading>
      <form
        className="filter-panel"
        key={Array.from(params)
          .filter(([k]) => k !== "cursor")
          .toString()}
        onSubmit={(e) => {
          e.preventDefault();
          const next = new URLSearchParams();
          for (const [k, v] of Object.entries(values(e.currentTarget)))
            if (v.trim())
              next.set(
                k,
                k === "from" || k === "to"
                  ? new Date(v).toISOString()
                  : v.trim(),
              );
          history([]);
          setParams(next);
        }}
      >
        <div className="filter-row">
          <Field name="Search text">
            <span className="searchbox">
              <Search size={16} />
              <input
                name="q"
                defaultValue={params.get("q") || ""}
                placeholder="Search event or payload"
              />
            </span>
          </Field>
          <Field name="Application">
            <input
              name="application"
              defaultValue={params.get("application") || ""}
              placeholder="All applications"
            />
          </Field>
          <Field name="Level">
            <select name="level" defaultValue={params.get("level") || ""}>
              <option value="">All levels</option>
              {["TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL"].map((l) => (
                <option key={l}>{l}</option>
              ))}
            </select>
          </Field>
          <button
            type="button"
            aria-expanded={advanced}
            onClick={() => setAdvanced(!advanced)}
          >
            <Filter size={15} /> Filters
          </button>
          <button className="primary">Search</button>
        </div>
        <div hidden={!advanced} className="extra-filters">
          <Field name="Stream">
            <input name="stream" defaultValue={params.get("stream") || ""} />
          </Field>
          <Field name="Exact event">
            <input name="event" defaultValue={params.get("event") || ""} />
          </Field>
          <Field name="Payload contains (JSON)">
            <input
              name="payload"
              defaultValue={params.get("payload") || ""}
              placeholder='{"currency":"USD"}'
            />
          </Field>
          <Field name="Source time from">
            <input
              name="from"
              type="datetime-local"
              step="1"
              defaultValue={dateInput("from")}
            />
          </Field>
          <Field name="Source time until">
            <input
              name="to"
              type="datetime-local"
              step="1"
              defaultValue={dateInput("to")}
            />
          </Field>
          <Field name="Integrity observation">
            <select
              name="integrity"
              defaultValue={params.get("integrity") || ""}
            >
              <option value="">All observations</option>
              {integrityOptions.map((i) => (
                <option key={i}>{i}</option>
              ))}
            </select>
          </Field>
          <Field name="Page size">
            <select name="limit" defaultValue={params.get("limit") || "100"}>
              {[10, 25, 50, 100, 500].map((n) => (
                <option key={n}>{n}</option>
              ))}
            </select>
          </Field>
          <button
            type="button"
            onClick={() => {
              setParams({});
              history([]);
            }}
          >
            Reset filters
          </button>
        </div>
      </form>
      <div className="panel">
        <header>
          <h2>Records</h2>
          <span className="sub">Newest source time first</span>
        </header>
        <ErrorLine error={query.error} />
        {query.isPending ? (
          <Loading />
        ) : query.data?.items.length ? (
          <div className="scroll">
            <table>
              <thead>
                {table.getHeaderGroups().map((g) => (
                  <tr key={g.id}>
                    {g.headers.map((h) => (
                      <th key={h.id}>
                        {flexRender(h.column.columnDef.header, h.getContext())}
                      </th>
                    ))}
                  </tr>
                ))}
              </thead>
              <tbody>
                {table.getRowModel().rows.map((r) => (
                  <tr key={r.original.id}>
                    {r.getVisibleCells().map((c) => (
                      <td key={c.id}>
                        {flexRender(c.column.columnDef.cell, c.getContext())}
                      </td>
                    ))}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          !query.error && <Empty>No records match these filters.</Empty>
        )}
        <footer className="pager">
          <span>{fmt(query.data?.items.length || 0)} records on this page</span>
          <button
            disabled={!params.has("cursor")}
            onClick={() => {
              const p = new URLSearchParams(params),
                last = previous.at(-1);
              if (last) p.set("cursor", last);
              else p.delete("cursor");
              history(previous.slice(0, -1));
              setParams(p);
            }}
          >
            <ChevronLeft size={14} /> Previous
          </button>
          <button
            disabled={!query.data?.nextCursor}
            onClick={() => {
              if (!query.data?.nextCursor) return;
              history([...previous, params.get("cursor") || ""]);
              const p = new URLSearchParams(params);
              p.set("cursor", query.data.nextCursor);
              setParams(p);
            }}
          >
            Next <ChevronRight size={14} />
          </button>
        </footer>
      </div>
    </>
  );
}
