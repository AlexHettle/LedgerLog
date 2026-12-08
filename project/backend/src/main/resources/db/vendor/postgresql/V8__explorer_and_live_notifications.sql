CREATE INDEX record_payload_search ON log_records USING gin (payload jsonb_path_ops);
CREATE INDEX record_org_ingested ON log_records(organization_id,ingested_at);
CREATE INDEX verification_result_ended ON verification_results(end_ms DESC,job_id);

-- NOTIFY is delivered after commit and coalesces identical messages within a transaction.
CREATE FUNCTION notify_console() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE org varchar(128);
BEGIN
    IF TG_TABLE_NAME = 'log_records' THEN
        org := NEW.organization_id;
    ELSE
        SELECT organization_id INTO org FROM verification_streams WHERE scope_key=NEW.scope_key;
    END IF;
    PERFORM pg_notify('ledgerlog_console', org);
    RETURN NULL;
END;
$$;
CREATE TRIGGER log_activity AFTER INSERT ON log_records FOR EACH ROW EXECUTE FUNCTION notify_console();
CREATE TRIGGER job_created AFTER INSERT ON verification_jobs FOR EACH ROW EXECUTE FUNCTION notify_console();
CREATE TRIGGER job_activity AFTER UPDATE ON verification_jobs FOR EACH ROW
    WHEN ((OLD.state,OLD.progress_seq,OLD.attempts) IS DISTINCT FROM (NEW.state,NEW.progress_seq,NEW.attempts))
    EXECUTE FUNCTION notify_console();
CREATE TRIGGER incident_activity AFTER INSERT OR UPDATE ON integrity_violations FOR EACH ROW EXECUTE FUNCTION notify_console();
