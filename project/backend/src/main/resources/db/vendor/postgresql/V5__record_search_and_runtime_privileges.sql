ALTER TABLE log_records ADD CONSTRAINT record_payload_object CHECK (jsonb_typeof(payload) = 'object');
CREATE INDEX record_text_search ON log_records USING gin (
    to_tsvector('simple'::regconfig, event || ' ' || payload::text)
);
GRANT UPDATE (enabled) ON applications TO ledgerlog_app;
