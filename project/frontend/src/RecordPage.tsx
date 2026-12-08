import { useState } from "react";
import { Link, useParams } from "react-router-dom";
import {
  Background,
  Controls,
  ReactFlow,
  Handle,
  Position,
  type NodeProps,
  type Node,
} from "@xyflow/react";
import "@xyflow/react/dist/style.css";
import { ArrowLeft } from "lucide-react";
import {
  useRead,
  stamp,
  short,
  type Detail,
  type Scan,
  type Finding,
} from "./console";
import {
  Panel,
  PageHeading,
  ErrorLine,
  Loading,
  IntegrityMark,
  ScanScope,
  Badge,
  Empty,
} from "./widgets";
type ChainNode = Node<
  { id: string; sequence: number; hash: string; current: boolean },
  "record"
>;
function RecordNode({ data }: NodeProps<ChainNode>) {
  return (
    <div className={data.current ? "chain-node current" : "chain-node"}>
      <Handle type="target" position={Position.Left} />
      <Link to={"/logs/" + data.id}>Sequence {data.sequence}</Link>
      <code>{short(data.hash)}</code>
      <Handle type="source" position={Position.Right} />
    </div>
  );
}
const nodeTypes = { record: RecordNode };
type Evidence = {
  scans: Scan[];
  checkpoints: {
    sequenceNo: number;
    digest: string;
    recordHash: string;
    registryVersion: number;
    registryDigest: string;
    objectVersion: string;
    objectKey: string;
  }[];
  violations: Finding[];
};
export default function RecordPage() {
  const { id } = useParams(),
    record = useRead<Detail>("/logs/" + id),
    ev = useRead<Evidence>("/logs/" + id + "/verification"),
    [tab, setTab] = useState("Signed event");
  const r = record.data;
  if (!r)
    return record.error ? <ErrorLine error={record.error} /> : <Loading />;
  let signed = r.canonicalText;
  try {
    signed = JSON.stringify(
      {
        ...JSON.parse(r.canonicalText),
        hash: r.recordHash,
        signature: r.signature,
      },
      null,
      2,
    );
  } catch {
    /* Preserve malformed evidence for inspection. */
  }
  const checkpoint = ev.data?.checkpoints[0];
  return (
    <>
      <Link className="back" to="/logs">
        <ArrowLeft size={14} /> Log explorer
      </Link>
      <PageHeading title={r.event}>
        <Badge value={r.level} />
      </PageHeading>
      <div className="record-meta">
        <div>
          <small>Application / stream</small>
          <strong>
            {r.applicationId} / {r.streamId}
          </strong>
        </div>
        <div>
          <small>Source time</small>
          {stamp(r.sourceTime)}
        </div>
        <div>
          <small>Ingested</small>
          {stamp(r.ingestedAt)}
        </div>
        <div>
          <small>Last observation</small>
          <IntegrityMark
            outcome={r.integrity}
            scan={
              r.scanMs == null
                ? null
                : {
                    endMs: r.scanMs,
                    fromSeq: r.fromSeq!,
                    boundarySeq: r.boundarySeq!,
                  }
            }
          />
        </div>
      </div>
      <Panel title="Chain neighborhood">
        <div className="chain">
          <ReactFlow
            key={r.id}
            nodeTypes={nodeTypes}
            nodes={r.neighbors.map((n, i) => ({
              id: n.id,
              type: "record",
              position: { x: i * 225, y: 5 },
              data: {
                id: n.id,
                sequence: n.sequenceNo,
                hash: n.recordHash,
                current: n.id === r.id,
              },
            }))}
            edges={r.neighbors
              .slice(1)
              .map((n, i) => ({
                id: n.id,
                source: r.neighbors[i].id,
                target: n.id,
                style: {
                  stroke:
                    n.previousHash === r.neighbors[i].recordHash
                      ? "#278372"
                      : "#b34436",
                  strokeWidth: 2,
                },
              }))}
            fitView
            fitViewOptions={{ maxZoom: 1, padding: 0.15 }}
            nodesDraggable={false}
            nodesConnectable={false}
            zoomOnScroll={false}
            minZoom={0.25}
            maxZoom={1.5}
          >
            <Background gap={18} />
            <Controls showInteractive={false} />
          </ReactFlow>
        </div>
      </Panel>
      <div className="detail-grid">
        <Panel title="Record evidence">
          <div className="tabs">
            {["Signed event", "Indexed payload", "Canonical bytes"].map((t) => (
              <button
                key={t}
                aria-pressed={t === tab}
                onClick={() => setTab(t)}
              >
                {t}
              </button>
            ))}
          </div>
          <pre>
            {tab === "Signed event"
              ? signed
              : tab === "Indexed payload"
                ? r.projectedPayload
                : r.canonicalBase64}
          </pre>
        </Panel>
        <Panel title="Signature and checkpoint">
          <dl>
            {Object.entries({
              "Record ID": r.id,
              Sequence: r.sequenceNo,
              "Signing key": r.keyId,
              "SHA-256": r.recordHash,
              "Previous hash": r.previousHash,
              "Ed25519 signature": r.signature,
              "Covering checkpoint": checkpoint
                ? "Sequence " + checkpoint.sequenceNo
                : "None recorded",
              "Checkpoint digest": checkpoint?.digest,
              "Object version": checkpoint?.objectVersion,
              "Registry digest": checkpoint?.registryDigest,
            })
              .filter(([, v]) => v != null)
              .map(([k, v]) => (
                <div key={k}>
                  <dt>{k}</dt>
                  <dd>{v}</dd>
                </div>
              ))}
          </dl>
        </Panel>
      </div>
      <Panel title="Verification history">
        <ErrorLine error={ev.error} />
        {ev.data?.scans.map((s) => (
          <div key={s.jobId} className="list-row">
            <div>
              <strong>{s.kind.toLowerCase()} scan</strong>
              <ScanScope scan={s} />
              <p>{s.evidence}</p>
            </div>
            <Badge value={s.outcome} />
          </div>
        ))}
        {ev.data?.scans.length === 0 && (
          <Empty>No scans recorded for this sequence.</Empty>
        )}
        {ev.data?.violations.map((v) => (
          <div key={v.id} className="list-row">
            <Link to={"/integrity?finding=" + v.id}>{v.category}</Link>
            <span>{v.evidence}</span>
          </div>
        ))}
      </Panel>
    </>
  );
}
