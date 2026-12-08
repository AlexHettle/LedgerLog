CREATE TABLE organizations (
    id varchar(128) PRIMARY KEY
);
CREATE TABLE ledger_users (
    username varchar(128) PRIMARY KEY,
    password_hash varchar(100) NOT NULL
);
CREATE TABLE organization_members (
    organization_id varchar(128) NOT NULL REFERENCES organizations(id),
    username varchar(128) NOT NULL REFERENCES ledger_users(username),
    member_role varchar(16) NOT NULL CHECK (member_role IN ('ADMIN', 'OPERATOR', 'VIEWER')),
    PRIMARY KEY (organization_id, username)
);
CREATE TABLE applications (
    id uuid PRIMARY KEY,
    organization_id varchar(128) NOT NULL REFERENCES organizations(id),
    application_id varchar(128) NOT NULL,
    UNIQUE (organization_id, application_id)
);
CREATE TABLE log_streams (
    id uuid PRIMARY KEY,
    application_pk uuid NOT NULL REFERENCES applications(id),
    stream_id varchar(128) NOT NULL,
    UNIQUE (application_pk, stream_id)
);
CREATE TABLE stream_heads (
    stream_pk uuid PRIMARY KEY REFERENCES log_streams(id),
    sequence_no bigint DEFAULT 0 NOT NULL CHECK (sequence_no BETWEEN 0 AND 9007199254740991),
    head_hash varchar(64) DEFAULT 'GENESIS' NOT NULL,
    CHECK ((sequence_no = 0 AND head_hash = 'GENESIS') OR (sequence_no > 0 AND length(head_hash) = 64))
);
CREATE TABLE producer_keys (
    stream_pk uuid NOT NULL REFERENCES log_streams(id),
    key_id varchar(128) NOT NULL,
    public_key varchar(128) NOT NULL,
    from_sequence bigint NOT NULL CHECK (from_sequence >= 1),
    manifest_version bigint NOT NULL CHECK (manifest_version >= 1),
    manifest_digest varchar(64) NOT NULL,
    PRIMARY KEY (stream_pk, key_id),
    UNIQUE (stream_pk, from_sequence)
);

GRANT SELECT ON ledger_users, organization_members TO ledgerlog_app;
GRANT SELECT, INSERT ON applications, log_streams, producer_keys TO ledgerlog_app;
GRANT SELECT, INSERT, UPDATE ON stream_heads TO ledgerlog_app;
