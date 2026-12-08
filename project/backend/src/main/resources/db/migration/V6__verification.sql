-- Preserve external scope and evidence even when a source row disappears.
CREATE TABLE verification_installation (
    singleton boolean PRIMARY KEY CHECK(singleton), pin varchar(64) NOT NULL
);
CREATE TABLE verification_streams (
    scope_key varchar(64) PRIMARY KEY, organization_id varchar(128) NOT NULL,
    application_id varchar(128) NOT NULL, stream_id varchar(128) NOT NULL,
    UNIQUE(organization_id,application_id,stream_id)
);
CREATE TABLE verification_jobs (
    id uuid PRIMARY KEY, scope_key varchar(64) NOT NULL REFERENCES verification_streams,
    kind varchar(16) NOT NULL CHECK (kind IN ('FULL','INCREMENTAL')),
    window_no bigint, state varchar(16) NOT NULL CHECK (state IN ('PENDING','RUNNING','RETRYING','COMPLETED','FAILED','CANCELLED')),
    created_ms bigint NOT NULL, due_ms bigint NOT NULL, attempts integer DEFAULT 0 NOT NULL,
    owner_id varchar(128), token uuid, lease_ms bigint, progress_seq bigint DEFAULT 0 NOT NULL,
    last_error varchar(256), UNIQUE(scope_key,kind,window_no)
);
CREATE INDEX verification_due ON verification_jobs(state,due_ms,lease_ms);
CREATE INDEX verification_by_stream ON verification_jobs(scope_key,created_ms);
CREATE TABLE verification_results (
    job_id uuid PRIMARY KEY REFERENCES verification_jobs, outcome varchar(40) NOT NULL,
    start_ms bigint NOT NULL, end_ms bigint NOT NULL, from_seq bigint NOT NULL, boundary_seq bigint NOT NULL,
    checked_count bigint NOT NULL, revoked_count bigint NOT NULL, failure_seq bigint, record_id uuid, evidence varchar(512) NOT NULL,
    registry_version bigint, registry_digest varchar(64), checkpoint_digest varchar(64)
);
CREATE TABLE integrity_checkpoints (
    scope_key varchar(64) NOT NULL REFERENCES verification_streams, sequence_no bigint NOT NULL CHECK(sequence_no>0),
    record_hash varchar(64) NOT NULL, digest varchar(64) NOT NULL, object_key varchar(1024) NOT NULL,
    object_version varchar(256) NOT NULL, registry_version bigint NOT NULL, registry_digest varchar(64) NOT NULL,
    PRIMARY KEY(scope_key,sequence_no)
);
CREATE TABLE integrity_violations (
    id uuid PRIMARY KEY, scope_key varchar(64) NOT NULL REFERENCES verification_streams,
    fingerprint varchar(64) NOT NULL UNIQUE, category varchar(40) NOT NULL, severity varchar(12) NOT NULL,
    sequence_no bigint, record_id uuid, evidence varchar(512) NOT NULL, first_ms bigint NOT NULL,
    last_ms bigint NOT NULL, observations bigint NOT NULL, cleared_ms bigint,
    status varchar(16) NOT NULL CHECK(status IN ('OPEN','ACKNOWLEDGED','INVESTIGATING','CLOSED'))
);
CREATE INDEX violations_by_stream ON integrity_violations(scope_key,last_ms);
CREATE TABLE violation_history (
    id uuid PRIMARY KEY, violation_id uuid NOT NULL REFERENCES integrity_violations,
    changed_ms bigint NOT NULL, username varchar(128) NOT NULL, status varchar(16) NOT NULL, note varchar(2048) NOT NULL
);
GRANT SELECT ON verification_installation TO ledgerlog_app;
GRANT SELECT, INSERT, UPDATE ON verification_streams,verification_jobs,integrity_violations TO ledgerlog_app;
GRANT SELECT, INSERT ON verification_results,integrity_checkpoints,violation_history TO ledgerlog_app;
