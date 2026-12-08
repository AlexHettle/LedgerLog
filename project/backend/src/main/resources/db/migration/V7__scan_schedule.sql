CREATE TABLE scan_schedules (
    organization_id varchar(128) PRIMARY KEY REFERENCES organizations(id),
    incremental_ms bigint NOT NULL CHECK(incremental_ms BETWEEN 60000 AND 86400000),
    full_ms bigint NOT NULL CHECK(full_ms BETWEEN incremental_ms AND 604800000)
);
GRANT SELECT,INSERT,UPDATE ON scan_schedules TO ledgerlog_app;
