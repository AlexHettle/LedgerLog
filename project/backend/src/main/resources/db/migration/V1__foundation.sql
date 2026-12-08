CREATE TABLE foundation (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    installation_id uuid NOT NULL DEFAULT gen_random_uuid()
);

INSERT INTO foundation DEFAULT VALUES;
GRANT SELECT ON foundation TO ledgerlog_app;
