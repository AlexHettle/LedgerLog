CREATE TABLE registry_updates (
    stream_pk uuid NOT NULL REFERENCES log_streams(id),
    version_no bigint NOT NULL CHECK (version_no >= 2),
    manifest_digest varchar(64) NOT NULL,
    PRIMARY KEY (stream_pk, version_no)
);
CREATE TABLE producer_credentials (
    id uuid PRIMARY KEY,
    application_pk uuid NOT NULL REFERENCES applications(id),
    verifier varchar(64) NOT NULL,
    revoked boolean DEFAULT false NOT NULL,
    UNIQUE (id, application_pk)
);
ALTER TABLE log_streams ADD UNIQUE (id, application_pk);
CREATE TABLE credential_streams (
    credential_id uuid NOT NULL,
    application_pk uuid NOT NULL,
    stream_pk uuid NOT NULL,
    PRIMARY KEY (credential_id, stream_pk),
    FOREIGN KEY (credential_id, application_pk) REFERENCES producer_credentials(id, application_pk),
    FOREIGN KEY (stream_pk, application_pk) REFERENCES log_streams(id, application_pk)
);
GRANT SELECT, INSERT ON registry_updates, credential_streams TO ledgerlog_app;
GRANT SELECT, INSERT, UPDATE ON producer_credentials TO ledgerlog_app;
