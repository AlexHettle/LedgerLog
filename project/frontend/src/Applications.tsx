import { useState } from "react";
import { KeyRound, Plus } from "lucide-react";
import { useRead, useScope, short, type App, type AppStream, type Scan } from "./console";
import {
  Badge,
  Empty,
  ErrorLine,
  Field,
  PageHeading,
  Panel,
  IntegrityMark,
  useAction,
  values,
} from "./widgets";

type Grant = {
  keyId: string;
  publicKey: string;
  fromSequence: number;
  throughSequence: number | null;
  revoked: boolean;
};
type Revision = { version: number; digest: string; keys: Grant[] };
type Credential = {
  id: string;
  streamIds: string[];
  revoked: boolean;
  token?: string;
};

export default function Applications() {
  const apps = useRead<App[]>("/applications"),
    [appId, selectApp] = useState(""),
    a = useAction();
  const app = appId ? apps.data?.find((v) => v.id === appId) : apps.data?.[0];
  return (
    <>
      <PageHeading title="Applications" />
      <ErrorLine error={apps.error} />
      <Panel title="Register application">
        <form
          className="form-row"
          onSubmit={async (e) => {
            e.preventDefault();
            const form = e.currentTarget;
            const item = await a.act<App>(
              "/applications",
              "POST",
              values(form),
              "Application registered",
            );
            if (item) {
              selectApp(item.id);
              form.reset();
            }
          }}
        >
          <Field name="Application ID">
            <input
              name="applicationId"
              required
              maxLength={128}
              placeholder="payments-api"
            />
          </Field>
          <button className="primary" disabled={a.busy}>
            <Plus size={15} /> Register application
          </button>
        </form>
        {a.feedback}
      </Panel>
      {apps.data?.length ? (
        <>
          <div className="form-row">
            <Field name="Manage application">
              <select
                value={app?.id}
                onChange={(e) => selectApp(e.target.value)}
              >
                {apps.data.map((v) => (
                  <option key={v.id} value={v.id}>
                    {v.applicationId}
                  </option>
                ))}
              </select>
            </Field>
            <Badge value={app?.enabled ? "ENABLED" : "DISABLED"} />
          </div>
          {app && <Manage key={app.id} app={app} />}
        </>
      ) : (
        <Empty>No registered applications</Empty>
      )}
    </>
  );
}
function Manage({ app }: { app: App }) {
  const base = "/applications/" + app.id,
    a = useAction(),
    streams = useRead<AppStream[]>(base + "/streams"),
    creds = useRead<Credential[]>(base + "/credentials");
  const [streamId, setStream] = useState(""),
    stream = streamId ? streams.data?.find((s) => s.id === streamId) : streams.data?.[0];
  const [token, setToken] = useState(""),
    [disabling, confirmDisable] = useState(false);
  return (
    <>
      <Panel title="Application status">
        <div className="list-row">
          <span>
            {app.applicationId} ·{" "}
            {app.enabled ? "Accepting records" : "Ingestion disabled"}
          </span>
          <button
            onClick={async () => {
              if (app.enabled && !disabling) {
                confirmDisable(true);
                return;
              }
              await a.act(
                base,
                "PATCH",
                { enabled: !app.enabled },
                "Application updated",
              );
              confirmDisable(false);
            }}
          >
            {app.enabled
              ? disabling
                ? "Confirm disable"
                : "Disable ingestion"
              : "Enable ingestion"}
          </button>
          {disabling && (
            <button onClick={() => confirmDisable(false)}>Keep enabled</button>
          )}
        </div>
      </Panel>
      <Panel title="Streams">
        <form
          className="form-row"
          onSubmit={async (e) => {
            e.preventDefault();
            const form = e.currentTarget;
            const result = await a.act<AppStream>(
              base + "/streams",
              "POST",
              values(form),
              "Stream registered",
            );
            if (result) {
              setStream(result.id);
              form.reset();
            }
          }}
        >
          <Field name="New stream ID">
            <input
              name="streamId"
              required
              maxLength={128}
              placeholder="orders"
            />
          </Field>
          <button disabled={a.busy}>Add stream</button>
        </form>
        <ErrorLine error={streams.error} />
        {stream && (
          <div className="form-row">
            <Field name="Manage stream">
              <select
                value={stream.id}
                onChange={(e) => setStream(e.target.value)}
              >
                {streams.data?.map((s) => (
                  <option value={s.id} key={s.id}>
                    {s.streamId}
                  </option>
                ))}
              </select>
            </Field>
            <span>
              Head {stream.sequence} · <code>{short(stream.headHash)}</code>
            </span>
          </div>
        )}
      </Panel>
      {stream && <Keys key={stream.id} base={base} app={app} stream={stream} />}
      <Panel title="Producer credentials">
        <ErrorLine error={creds.error} />
        <form
          onSubmit={async (e) => {
            e.preventDefault();
            const form = e.currentTarget,
              ids = new FormData(form).getAll("streams");
            if (!ids.length) {
              form.reportValidity();
              return;
            }
            setToken("");
            const result = await a.act<Credential>(
              base + "/credentials",
              "POST",
              { streamIds: ids },
              "Credential issued",
            );
            if (result?.token) setToken(result.token);
          }}
        >
          <Field name="Authorized streams">
            <select
              multiple
              required
              name="streams"
              size={Math.max(2, Math.min(5, streams.data?.length || 2))}
            >
              {streams.data?.map((s) => (
                <option key={s.id}>{s.streamId}</option>
              ))}
            </select>
          </Field>
          <button disabled={a.busy || !streams.data?.length}>
            <KeyRound size={14} /> Issue credential
          </button>
        </form>
        {token && (
          <div className="secret">
            <strong>Copy this token now. It is displayed once.</strong>
            <code>{token}</code>
            <button onClick={() => setToken("")}>Hide token</button>
          </div>
        )}
        {creds.data?.map((c) => (
          <div className="list-row" key={c.id}>
            <div>
              <code>{c.id}</code>
              <small>{c.streamIds.join(", ")}</small>
            </div>
            {c.revoked ? (
              <Badge value="REVOKED" />
            ) : (
              <button
                disabled={a.busy}
                onClick={() =>
                  a.act(
                    base + "/credentials/" + c.id + "/revoke",
                    "POST",
                    undefined,
                    "Credential revoked",
                  )
                }
              >
                Revoke credential
              </button>
            )}
          </div>
        ))}
      </Panel>
      {a.feedback}
    </>
  );
}
function Keys({
  base,
  app,
  stream,
}: {
  base: string;
  app: App;
  stream: AppStream;
}) {
  const { org } = useScope();
  const rev = useRead<Revision>(
      base + "/key-registry?streamId=" + encodeURIComponent(stream.streamId),
    ),
    a = useAction();
  const boundary = {
    streamId: stream.streamId,
    expectedVersion: rev.data?.version,
    expectedHead: stream.sequence,
  };
  const integrity = useRead<{outcome:string; unresolvedCount:number; lastScan:Scan|null}>(
    "/streams/" + stream.id + "/integrity",
  );
  return (
    <>
      <Panel title="Stream integrity">
        <ErrorLine error={integrity.error} />
        {integrity.data && <div className="list-row">
          <IntegrityMark outcome={integrity.data.outcome} scan={integrity.data.lastScan} />
          <span>{integrity.data.unresolvedCount} unresolved findings</span>
        </div>}
      </Panel>
      <Panel title="Signing keys">
        {rev.data && <p className="sub">Registry version {rev.data.version} · <code title={rev.data.digest}>{short(rev.data.digest)}</code></p>}
        <ErrorLine error={rev.error} />
        {rev.data?.keys.map((g) => (
          <div className="list-row" key={g.keyId}>
            <div>
              <strong>{g.keyId}</strong>
              <small>
                Sequence {g.fromSequence}–{g.throughSequence ?? "present"} ·{" "}
                {g.revoked ? "Revoked" : "Registered"}
              </small>
              <code title={g.publicKey}>{short(g.publicKey)}</code>
            </div>
            {!g.revoked && (
              <button
                disabled={a.busy}
                onClick={() =>
                  a.act(
                    base + "/keys/revoke?keyId=" + encodeURIComponent(g.keyId),
                    "POST",
                    boundary,
                    "Key revoked",
                  )
                }
              >
                Revoke key
              </button>
            )}
          </div>
        ))}
        <form
          onSubmit={async (e) => {
            e.preventDefault();
            const form = e.currentTarget;
            const result = await a.act(
              base + "/keys",
              "POST",
              {
                ...values(form),
                ...(rev.data?.version
                  ? boundary
                  : { streamId: stream.streamId }),
              },
              "Signing key saved",
            );
            if (result) form.reset();
          }}
        >
          <div className="form-row">
            <Field name="Key ID">
              <input name="keyId" required maxLength={128} />
            </Field>
            <Field name="Ed25519 public key (SPKI Base64)">
              <input name="publicKey" required maxLength={128} />
            </Field>
            <button disabled={a.busy || rev.isPending || !!rev.error}>
              {rev.data?.version ? "Rotate key" : "Register key"}
            </button>
          </div>
        </form>
        {a.feedback}
      </Panel>
      <Panel title="Java SDK example">
        <pre>
          {[
            "var config = new ProducerConfig(",
            "    URI.create(" +
              JSON.stringify(window.location.origin + "/api/v1/logs") +
              "),",
            "    new StreamScope(" +
              [org, app.applicationId, stream.streamId]
                .map((s) => JSON.stringify(s))
                .join(", ") +
              "),",
            "    " +
              JSON.stringify(
                rev.data?.keys.find(
                  (g) => !g.revoked && g.throughSequence == null,
                )?.keyId || "your-key-id",
              ) +
              ", (purpose, scope, id) -> privateKey,",
            '    token, Path.of("producer-state", "stream.sqlite"), 10000, Duration.ofSeconds(10));',
            "try (var logger = new ProducerLogger(config)) {",
            '    logger.info("ORDER_CREATED", Map.of("source", "checkout"));',
            "    logger.flush(Duration.ofSeconds(10));",
            "}",
          ].join("\n")}
        </pre>
        <p className="sub">
          Supply the matching private key, scoped bearer token, and a separate
          queue file for each stream.
        </p>
      </Panel>
    </>
  );
}
