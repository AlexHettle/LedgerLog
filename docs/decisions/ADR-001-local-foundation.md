# ADR 001 · Local Docker foundation

The specification calls for a local Docker-only application and a separate repeatable test environment. LedgerLog uses a shared Compose service definition with local, development and standalone test entry points. Per-project networks and volumes let the test runner operate while the normal application is running. Only the local frontend publishes a port, on loopback.

The API and worker use one Java 21 codebase and the same image recipe. Flyway runs in a separate one-shot profile with database owner credentials. The API and worker have read access to the migrated foundation table and local object storage. The worker binds its health listener to container loopback. Later job processing will require additional, explicit grants. A health response checks a row created by Flyway and makes a signed S3 HeadBucket call. PostgreSQL and object storage each have their own readiness probe.

A one-shot BusyBox initializer writes random credentials to project-scoped, consumer-specific volumes. Atomic file replacement and reuse across normal starts preserve service identity. Runtime processes mount only the volumes they require, read-only. MinIO retains object versions for the registry and signed checkpoints.

The MinIO binary and image endpoints checked during implementation did not provide the selected community artifacts. The container build uses upstream source archives for the server and client, pinned by commit and checked by SHA-256. Go is confined to Docker build stages. This adds time and disk use on the initial build. The container build and memory settings still require validation on a Linux Docker engine.

The development overlay runs Vite with mounted source and can rebuild backend containers with Compose Watch. The standard runner uses the pinned frontend lockfile and preloads Maven’s test dependencies during its image build. Its runtime network is private and it has no Docker socket. An optional host-side Compose check exercises actual container recreation and volume retention.

Alternatives considered included requiring host credentials or toolchains before first startup, using the database owner in the API, and sharing a test database with the normal stack. Each introduces additional setup, privileges, or the risk of changing normal application data. Foundation tests exercise clean readiness, both persistence layers, isolation and failure reporting.
