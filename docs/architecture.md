# From a producer call to an integrity finding

## Local processes and trust boundaries

```mermaid
flowchart LR
  Producer["Java SDK + Ed25519 key"] --> Queue["Producer SQLite queue"]
  Queue -->|signed envelopes + scoped bearer| Edge["Loopback Nginx"]
  Browser["Operator browser"] -->|session + CSRF| Edge
  Edge --> UI["React console"]
  Edge --> API["Spring API"]
  API -->|records, projections, heads, jobs| DB[(PostgreSQL)]
  API -->|signed registry versions| Store[(MinIO)]
  Worker["Verification worker"] -->|snapshot reads, results| DB
  Worker -->|read registry, publish checkpoints| Store
  Worker --> Witness["Separate witness volume"]
  Pin["Pinned registry public key"] --> Worker
```

A producer's private key stays with its sequencer. API authorization controls who may submit an event. The signature and registry range establish which signing key authorized the event at its sequence. Nginx exposes the console and API on the same local origin. Browser live updates signal commits and the explorer fetches the authorized records.

## Data relationships

```mermaid
erDiagram
    organizations ||--o{ organization_members : includes
    ledger_users ||--o{ organization_members : holds
    organizations ||--o{ applications : owns
    applications ||--o{ log_streams : registers
    applications ||--o{ producer_credentials : issues
    producer_credentials ||--o{ credential_streams : grants
    log_streams ||--o{ credential_streams : permits
    log_streams ||--|| stream_heads : tracks
    log_streams ||--o{ log_records : orders
    log_streams ||--o{ producer_keys : authorizes
    verification_streams ||--o{ verification_jobs : schedules
    verification_jobs ||--o| verification_results : concludes
    verification_streams ||--o{ integrity_checkpoints : anchors
    verification_streams ||--o{ integrity_violations : identifies
    integrity_violations ||--o{ violation_history : records
```

The verification scope identifies the external organization, application and stream independently of the source row. A worker can rediscover a scope from the witness after a database row disappears. A checkpoint row names the digest and specific object version. [SQL migrations](../project/backend/src/main/resources/db/migration)

## Delivery, verification and investigation

```mermaid
sequenceDiagram
    participant P as Producer SDK
    participant A as API
    participant D as PostgreSQL
    participant W as Worker
    participant V as MinIO and witness
    participant O as Operator
    P->>P: Assign sequence, sign and commit bytes to SQLite
    P->>A: Send signed record with credential
    A->>D: Lock stream and commit evidence, projection and head
    A-->>P: Receipt for committed record
    A-->>O: Live notification
    W->>D: Capture boundary and scan ordered records
    W->>V: Verify registry and prior checkpoint
    alt Verified boundary
        W->>V: Publish, read back and witness version
        W->>D: Commit result and checkpoint reference
    else Integrity mismatch
        W->>D: Record failed result and finding
        O->>A: Inspect evidence and record investigation
    end
```

An interrupted client retries the same bytes. An identical retry gets a receipt for the original record. The worker records each scan's boundary so operators can tell how much history its result covers.
