import { useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { Play, ShieldCheck } from "lucide-react";
import {
  useRead,
  useScope,
  stamp,
  type Finding,
  type Job,
  type Stream,
  type Schedule,
} from "./console";
import {
  Badge,
  Empty,
  ErrorLine,
  Field,
  Loading,
  PageHeading,
  Panel,
  ScanScope,
  useAction,
  values,
} from "./widgets";

export function Integrity() {
  const [params, setParams] = useSearchParams(),
    selected = params.get("finding") || "",
    { role } = useScope(),
    action = useAction();
  const findings = useRead<Finding[]>("/violations?limit=500"),
    detail = useRead<Finding>("/violations/" + selected, !!selected);
  const f = detail.data;
  return (
    <>
      <PageHeading title="Integrity center" />
      <ErrorLine error={findings.error || detail.error} />
      <Panel title="Findings">
        {findings.isPending ? (
          <Loading />
        ) : findings.data?.length ? (
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>Category</th>
                  <th>Application / stream</th>
                  <th>First affected sequence</th>
                  <th>Investigation</th>
                  <th>Last seen</th>
                </tr>
              </thead>
              <tbody>
                {findings.data.map((v) => (
                  <tr key={v.id}>
                    <td>
                      <button
                        className="text-button"
                        onClick={() => setParams({ finding: v.id })}
                      >
                        {v.category}
                      </button>
                    </td>
                    <td>
                      {v.applicationId} / {v.streamId}
                    </td>
                    <td>{v.sequenceNo ?? "—"}</td>
                    <td>
                      <Badge value={v.status} />
                    </td>
                    <td>{stamp(v.lastMs)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          <Empty>No integrity findings recorded</Empty>
        )}
      </Panel>
      {f && (
        <Panel title="Investigation">
          <div className="split-head">
            <div>
              <h3>{f.category}</h3>
              <p>
                {f.applicationId} / {f.streamId}
              </p>
            </div>
            <Badge value={f.severity} />
          </div>
          <p>{f.evidence}</p>
          <dl className="columns">
            {Object.entries({
              "First observed": stamp(f.firstMs),
              "Last observed": stamp(f.lastMs),
              Sequence: f.sequenceNo ?? "Unknown",
              Observations: f.observations,
              "Technical clearance": f.clearedMs
                ? stamp(f.clearedMs)
                : "Unresolved",
            }).map(([k, v]) => (
              <div key={k}>
                <dt>{k}</dt>
                <dd>{v}</dd>
              </div>
            ))}
          </dl>
          {role !== "VIEWER" && (
            <>
              <Link
                className="button"
                to={
                  "/jobs?application=" +
                  encodeURIComponent(f.applicationId) +
                  "&stream=" +
                  encodeURIComponent(f.streamId)
                }
              >
                Verify affected stream
              </Link>
              <form
                key={f.id + f.status}
                onSubmit={async (e) => {
                  e.preventDefault();
                  const form = e.currentTarget;
                  await action.act(
                    "/violations/" + f.id,
                    "PATCH",
                    values(form),
                    "Investigation updated",
                  );
                }}
              >
                <Field name="Investigation status">
                  <select name="status" defaultValue={f.status}>
                    {["OPEN", "ACKNOWLEDGED", "INVESTIGATING", "CLOSED"].map(
                      (s) => (
                        <option key={s}>{s}</option>
                      ),
                    )}
                  </select>
                </Field>
                <Field name="Investigation note">
                  <textarea name="note" maxLength={2048} rows={3} />
                </Field>
                <button className="primary" disabled={action.busy}>
                  Save investigation
                </button>
              </form>
              {action.feedback}
            </>
          )}
          <h3>History</h3>
          {f.history?.length ? (
            f.history.map((h, i) => (
              <div className="list-row" key={i}>
                <div>
                  <strong>{h.username}</strong>
                  <small>{stamp(h.changedMs)}</small>
                  <p>{h.note}</p>
                </div>
                <Badge value={h.status} />
              </div>
            ))
          ) : (
            <p className="sub">No investigation updates yet.</p>
          )}
        </Panel>
      )}
    </>
  );
}
export function Jobs() {
  const { role } = useScope(),
    [params, setParams] = useSearchParams(),
    jobId = params.get("job"),
    [search, setSearch] = useState(params.get("application") || ""),
    [offset, setOffset] = useState(0);
  const streams = useRead<Stream[]>(
    "/catalog/streams?q=" + encodeURIComponent(search) + "&offset=" + offset,
    role !== "VIEWER",
  );
  const jobs = useRead<Job[]>("/verification/jobs?limit=500"),
    one = useRead<Job>("/verification/jobs/" + jobId, !!jobId),
    action = useAction();
  const desired = streams.data?.find(
    (s) =>
      s.applicationId === params.get("application") &&
      s.streamId === params.get("stream"),
  )?.id;
  return (
    <>
      <PageHeading title="Verification jobs">
        <Link className="button" to="/settings">
          Scan schedule
        </Link>
      </PageHeading>
      <ErrorLine error={jobs.error || one.error || streams.error} />
      {role !== "VIEWER" && (
        <Panel title="Run a verification">
          <form
            className="form-row"
            onSubmit={async (e) => {
              e.preventDefault();
              const body = values(e.currentTarget);
              const job = await action.act<{ id: string }>(
                "/verification/jobs",
                "POST",
                { streamId: body.streamId, kind: body.kind },
                "Verification queued",
              );
              if (job) setParams({ job: job.id });
            }}
          >
            <Field name="Find stream">
              <input
                value={search}
                onChange={(e) => {
                  setSearch(e.target.value);
                  setOffset(0);
                }}
                placeholder="Application or stream"
              />
            </Field>
            <Field name="Stream to verify">
              <select
                name="streamId"
                key={desired || search + offset}
                defaultValue={desired}
                required
              >
                {(streams.data || []).map((s) => (
                  <option key={s.id} value={s.id}>
                    {s.applicationId} / {s.streamId}
                  </option>
                ))}
              </select>
            </Field>
            <Field name="Scan kind">
              <select name="kind">
                <option>FULL</option>
                <option>INCREMENTAL</option>
              </select>
            </Field>
            <button
              className="primary"
              disabled={!streams.data?.length || action.busy}
            >
              <Play size={14} /> Queue scan
            </button>
          </form>
          {(offset > 0 || streams.data?.length === 100) && (
            <div className="actions">
              <button
                disabled={!offset}
                onClick={() => setOffset(offset - 100)}
              >
                Previous streams
              </button>
              <button
                disabled={streams.data?.length !== 100}
                onClick={() => setOffset(offset + 100)}
              >
                More streams
              </button>
            </div>
          )}
          {action.feedback}
        </Panel>
      )}
      <Panel title="Job history">
        {jobs.isPending ? (
          <Loading />
        ) : jobs.data?.length ? (
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>Job</th>
                  <th>Application / stream</th>
                  <th>State</th>
                  <th>Progress</th>
                  <th>Queued</th>
                </tr>
              </thead>
              <tbody>
                {jobs.data.map((j) => (
                  <tr key={j.id}>
                    <td>
                      <button
                        className="text-button"
                        onClick={() => setParams({ job: j.id })}
                      >
                        {j.kind} · {j.id.slice(0, 8)}
                      </button>
                    </td>
                    <td>
                      {j.applicationId} / {j.streamId}
                    </td>
                    <td>
                      <Badge value={j.state} />
                    </td>
                    <td>Seq {j.progressSeq}</td>
                    <td>{stamp(j.createdMs)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          <Empty>No verification jobs yet</Empty>
        )}
      </Panel>
      {one.data && (
        <Panel title="Job detail">
          <h3>
            {one.data.applicationId} / {one.data.streamId}
          </h3>
          <p>
            <code>{one.data.id}</code>
          </p>
          <div className="actions">
            <Badge value={one.data.state} />
            <span>
              Attempt {one.data.attempts} · Sequence {one.data.progressSeq}
            </span>
          </div>
          {one.data.lastError && <p>{one.data.lastError}</p>}
          {one.data.result && (
            <div className="scan-strip">
              <ShieldCheck />
              <div>
                <Badge value={one.data.result.outcome} />
                <ScanScope scan={one.data.result} />
                <p>{one.data.result.evidence}</p>
                <small>
                  {one.data.result.checkedCount} checked ·{" "}
                  {one.data.result.revokedCount} historical revoked-key records
                </small>
              </div>
            </div>
          )}
          {role !== "VIEWER" &&
            ["PENDING", "RUNNING", "RETRYING"].includes(one.data.state) && (
              <button
                disabled={action.busy}
                onClick={() =>
                  action.act(
                    "/verification/jobs/" + one.data!.id + "/cancel",
                    "POST",
                    undefined,
                    "Job cancelled",
                  )
                }
              >
                Cancel job
              </button>
            )}
        </Panel>
      )}
    </>
  );
}
export function Settings() {
  const { org, role, username } = useScope(),
    q = useRead<Schedule>("/verification/settings"),
    a = useAction();
  return (
    <>
      <PageHeading title="Settings" />
      <Panel title="Workspace access">
        <dl className="columns">
          <div>
            <dt>Organization</dt>
            <dd>{org}</dd>
          </div>
          <div>
            <dt>Account</dt>
            <dd>{username}</dd>
          </div>
          <div>
            <dt>Role</dt>
            <dd>{role}</dd>
          </div>
        </dl>
      </Panel>
      <Panel title="Verification schedule">
        <ErrorLine error={q.error} />
        {q.data && (
          <form
            key={JSON.stringify(q.data)}
            onSubmit={async (e) => {
              e.preventDefault();
              const f = values(e.currentTarget);
              await a.act(
                "/verification/settings",
                "PUT",
                {
                  incrementalMs: Number(f.incremental) * 60000,
                  fullMs: Number(f.full) * 60000,
                },
                "Schedule saved",
              );
            }}
          >
            <div className="form-row">
              <Field name="Incremental interval (minutes)">
                <input
                  name="incremental"
                  type="number"
                  min="1"
                  max="1440"
                  required
                  readOnly={role !== "ADMIN"}
                  defaultValue={q.data.incrementalMs / 60000}
                />
              </Field>
              <Field name="Full interval (minutes)">
                <input
                  name="full"
                  type="number"
                  min="1"
                  max="10080"
                  required
                  readOnly={role !== "ADMIN"}
                  defaultValue={q.data.fullMs / 60000}
                />
              </Field>
              {role === "ADMIN" && (
                <button className="primary" disabled={a.busy}>
                  Save schedule
                </button>
              )}
            </div>
            <p className="sub">
              Incremental scans check the tail from its checkpoint. Full scans
              revisit the retained history.
            </p>
            {a.feedback}
          </form>
        )}
      </Panel>
    </>
  );
}
