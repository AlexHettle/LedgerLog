# Trust and recovery

A successful scan ties a stream boundary to producer signatures, hash links, a particular signed key registry and previously witnessed checkpoints. Searchable columns are compared against the original signed bytes. Anyone who needs to establish the business truth of a payment still needs a source such as the payment processor. A compromised producer can sign a false statement.

| Component | What operators must protect |
| --- | --- |
| Producer | Keep each Ed25519 signing identity and SQLite queue under the producer's control. One sequencer owns a stream. A stolen bearer can submit already-signed bytes within its scope. A stolen signing key can sign new statements wherever its range and credential permit. |
| Registry and checkpoints | Preserve the trusted registry public pin, signing identities, versioned MinIO objects and the independent worker witness. An administrator controlling all of these and the database can roll the whole installation back. Keep an independently protected, dated copy of the expected pins, scope boundaries, checkpoint digests and object versions. |
| Operator console | Restrict host and volume access. The local default uses loopback HTTP and a session scoped to an organization. Investigation notes and scan outcomes retain the record of a finding after repair. |
| Detection window | A full scan revisits old records. An incremental scan covers its anchor and the newer tail. The newest unwitnessed suffix can disappear if both records and head are rewound together. Events lost before signing or delivery need independent reconciliation. |

## Preserve and restore a local installation

1. Pause new producer writes. Flush each SDK queue if possible and retain the entire producer state directory, including any pending queue and signing identity. Record which streams still have pending bytes.
2. Take a full scan of each reachable stream. Save its boundary, hash, registry digest, checkpoint digest and object version independently. Preserve any open findings even if a clean checkpoint cannot be issued.
3. Run `docker compose stop` to quiesce the installation. Inventory the named volumes with `docker volume ls --filter label=com.docker.compose.project=ledgerlog` (substitute the actual project name). Take a cold backup of **all** project volumes at this boundary with a volume-aware backup tool. Preserve file ownership, modes and contents. Include PostgreSQL, object versions, witness, identities, pins, runtime credentials, bootstrap and any demo state. Protect and control access to the backup as secrets.
4. Restore into an isolated, stopped Compose project using the same release and compatible PostgreSQL/MinIO versions. Restore each named volume to its corresponding new project volume **before first start**. Fresh initialization creates different keys and credentials. Keep original volumes and independent evidence available.
5. Start the restored stack and check health, installation identity, organization access, key ranges and stream heads. Compare registry pins and checkpoint versions against the independent copy. Queue full scans and inspect unresolved findings. Resume one producer per stream using its original identity and SQLite state after reconciling pending sequences with the acknowledged head.

A process restart, a lease recovery and a volume-preserving container recreation have automated coverage. A complete backup-media restore requires an operator drill with the selected backup tool. Missing protected material or disagreement with the independent checkpoint calls for preserving evidence and investigating before resuming writes. [Worker recovery and publication order](verification.md) · [Producer queue recovery](producer-sdk.md)
