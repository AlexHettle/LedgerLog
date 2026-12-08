CREATE TABLE archive_segments (
    id uuid PRIMARY KEY,
    stream_pk uuid NOT NULL REFERENCES log_streams(id),
    first_sequence bigint NOT NULL CHECK (first_sequence >= 1),
    last_sequence bigint NOT NULL CHECK (last_sequence >= first_sequence),
    object_key varchar(1024) NOT NULL,
    object_version varchar(256) NOT NULL,
    archive_digest varchar(64) NOT NULL,
    eligible_after_ms bigint,
    UNIQUE(stream_pk, first_sequence),
    UNIQUE(stream_pk, last_sequence)
);
GRANT SELECT, INSERT ON archive_segments TO ledgerlog_app;
