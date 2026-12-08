# ADR 003 · Transactional delivery and independent checkpoint evidence

**Status** Accepted for the local release.

A lost HTTP response and a changed database row present different problems. The producer stores exact signed bytes and sequence in SQLite before returning to its caller. The API serializes commits per stream and updates records, search projections and head in one transaction. An identical retry is idempotent. A conflicting retry reports a conflict. This costs an ordered write per stream and allows separate streams to advance concurrently.

The worker verifies a repeatable-read snapshot, publishes a signed checkpoint to versioned MinIO, reads back the exact version and maintains a separate witness. Fenced job attempts prevent an expired worker from finalizing another attempt. Operators can distinguish a clean boundary from an inconclusive scan, a changed projection or a missing checkpointed suffix. A checkpoint held only alongside the SQL rows could disappear in the same rollback. Local volumes share a host trust boundary, so an independent backup remains necessary.

PostgreSQL also serves search. The release enables JDBC batch rewriting and resolves an application's internal ID before ordered browsing. These changes reduced measured batch latency and warmed browse latency on the preserved corpus. Full-scan time and sustained throughput still miss the specified goals. [Measurements](../benchmarks.md) · [Threat model and restoration](../operations.md)
