ALTER TABLE applications ADD COLUMN enabled boolean DEFAULT true NOT NULL;
ALTER TABLE applications ADD UNIQUE (id, organization_id);

CREATE TABLE log_records (
    id uuid PRIMARY KEY,
    organization_id varchar(128) NOT NULL,
    application_pk uuid NOT NULL,
    stream_pk uuid NOT NULL,
    sequence_no bigint NOT NULL CHECK (sequence_no BETWEEN 1 AND 9007199254740991),
    canonical_bytes bytea NOT NULL CHECK (octet_length(canonical_bytes) BETWEEN 1 AND 65536),
    signature bytea NOT NULL CHECK (octet_length(signature) = 64),
    record_hash varchar(64) NOT NULL CHECK (record_hash ~ '^[0-9a-f]{64}$'),
    previous_hash varchar(64) NOT NULL,
    key_id varchar(128) NOT NULL CHECK (octet_length(key_id) BETWEEN 1 AND 128),
    source_time timestamp(3) with time zone NOT NULL,
    ingested_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    level varchar(5) NOT NULL CHECK (level IN ('TRACE','DEBUG','INFO','WARN','ERROR','FATAL')),
    event varchar(128) NOT NULL CHECK (octet_length(event) BETWEEN 1 AND 128),
    payload jsonb NOT NULL,
    FOREIGN KEY (application_pk, organization_id) REFERENCES applications(id, organization_id),
    FOREIGN KEY (stream_pk, application_pk) REFERENCES log_streams(id, application_pk),
    UNIQUE (stream_pk, sequence_no),
    CHECK ((sequence_no = 1 AND previous_hash = 'GENESIS') OR
           (sequence_no > 1 AND previous_hash ~ '^[0-9a-f]{64}$'))
);
CREATE INDEX record_org_time ON log_records(organization_id, source_time DESC, id DESC);
CREATE INDEX record_app_time ON log_records(organization_id, application_pk, source_time DESC, id DESC);
CREATE INDEX record_app_level ON log_records(application_pk, level, source_time DESC, id DESC);
CREATE INDEX record_app_event ON log_records(application_pk, event, source_time DESC, id DESC);
GRANT SELECT, INSERT ON log_records TO ledgerlog_app;

-- Version one already has a single range in producer_keys. Later snapshots may contain zero or more.
ALTER TABLE registry_updates ADD COLUMN range_count integer CHECK (range_count >= 0);
CREATE TABLE registry_key_ranges (
    stream_pk uuid NOT NULL,
    version_no bigint NOT NULL,
    key_id varchar(128) NOT NULL,
    public_key varchar(128) NOT NULL,
    from_sequence bigint NOT NULL CHECK (from_sequence BETWEEN 1 AND 9007199254740991),
    through_sequence bigint CHECK (through_sequence BETWEEN from_sequence AND 9007199254740991),
    revoked boolean NOT NULL,
    PRIMARY KEY (stream_pk, version_no, key_id),
    UNIQUE (stream_pk, version_no, from_sequence),
    FOREIGN KEY (stream_pk, version_no) REFERENCES registry_updates(stream_pk, version_no)
);
GRANT SELECT, INSERT ON registry_key_ranges TO ledgerlog_app;
