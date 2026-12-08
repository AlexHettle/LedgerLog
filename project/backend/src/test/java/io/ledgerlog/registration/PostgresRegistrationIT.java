package io.ledgerlog.registration;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Runs the registration contract on PostgreSQL. Explicit IT selection keeps native Maven Docker-free. */
class PostgresRegistrationIT extends AdminWorkflowTest {
    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry properties) throws SQLException {
        properties.add("spring.datasource.hikari.data-source-properties.reWriteBatchedInserts", () -> "true");
        if ("1".equals(System.getenv("LEDGERLOG_COMPOSE_REGISTRATION_DB"))) {
            // The dedicated Compose test database has no production volumes or credentials.
            String server = "jdbc:postgresql://registration-db:5432/";
            String database = "registration_" + UUID.randomUUID().toString().replace("-", "");
            try (var connection = DriverManager.getConnection(server + "postgres", "fixture", "registration-fixture-only");
                 var statement = connection.createStatement()) {
                statement.execute("create database " + database);
            }
            properties.add("spring.datasource.url", () -> server + database);
            properties.add("spring.datasource.username", () -> "fixture");
            properties.add("spring.datasource.password", () -> "registration-fixture-only");
        } else {
            properties.add("spring.datasource.url", () -> "jdbc:tc:postgresql:17.9-bookworm:///registration");
            properties.add("spring.datasource.driver-class-name", () -> "org.testcontainers.jdbc.ContainerDatabaseDriver");
            properties.add("spring.datasource.username", () -> "test");
            properties.add("spring.datasource.password", () -> "test");
        }
    }

    @Override
    String prepareDatabase() {
        db.execute("do $$ begin create role ledgerlog_app; exception when duplicate_object then null; end $$");
        return "postgresql";
    }

    @Test
    void searchScopesCursorEvidenceAnalyticsAndSettings() throws Exception {
        var p = producer();
        var first = record(p, 1, "GENESIS");
        var a = submit(p, first);
        assertEquals(201, a.code());
        assertEquals(201, submit(p, record(p, 2, hash(first))).code());
        String logs = "/api/v1/logs", app = p.scope().applicationId();
        var admin = login("admin");
        var viewer = login("reader");
        var query = java.util.Map.of("application",app, "stream","orders", "level","INFO", "event","ORDER_CREATED",
                "q","currency", "payload","{\"units\":2}", "integrity","NOT_VERIFIED", "limit","1");
        var request = get(logs);
        query.forEach(request::param);
        var page = send(viewer,"local",request,null,200);
        String cursor = page.required("nextCursor").textValue();
        assertNotNull(cursor);
        var next = get(logs).param("cursor",cursor);
        query.forEach(next::param);
        var second = send(viewer,"local",next,null,200);
        assertNotEquals(page.at("/items/0/id"),second.at("/items/0/id"));
        assertTrue(second.required("nextCursor").isNull());
        var other = get(logs).param("cursor",cursor);
        query.forEach(other::param);
        send(admin,"other",other,null,400);
        send(viewer,"local",get(logs).param("limit","501"),null,400);
        send(viewer,"local",get(logs).param("payload","[]"),null,400);
        String detail = logs + "/" + a.body().required("recordId").asText();
        send(admin,"other",get(detail),null,404);
        send(viewer,"other",get(detail),null,403);
        send(viewer,"other",get(logs+"/live").param("organization","other"),null,403);
        // Deliberately reorder the disposable PostgreSQL heap independently of logical chain order.
        tx.executeWithoutResult(t -> {
            db.execute("create index fixture_reverse_stream on log_records(stream_pk,sequence_no desc)");
            db.execute("cluster log_records using fixture_reverse_stream");
            db.execute("drop index fixture_reverse_stream");
        });
        assertEquals(java.util.List.of(2L,1L),db.queryForList(
                "select sequence_no from log_records where stream_pk=? order by ctid",Long.class,p.pk()));
        assertEquals("VERIFIED",run(p,VerificationJobs.Kind.FULL).get("outcome"));
        var row = send(viewer,"local",get(detail),null,200);
        assertEquals("VERIFIED",row.required("integrity").asText());
        assertEquals(2,row.required("neighbors").size());
        assertEquals(hash(first),io.ledgerlog.crypto.Sha256Hasher.hash(java.util.Base64.getDecoder()
                .decode(row.required("canonicalBase64").asText())));
        var evidence = send(viewer,"local",get(detail+"/verification"),null,200);
        assertEquals(2,evidence.at("/scans/0/boundarySeq").longValue());
        assertEquals(2,evidence.at("/checkpoints/0/sequenceNo").longValue());
        assertEquals(24,send(viewer,"local",get("/api/v1/analytics/ingestion"),null,200).required("hours").size());
        assertEquals(0,send(admin,"other",get("/api/v1/analytics/storage"),null,200).required("evidenceBytes").longValue());
        String settings = "/api/v1/verification/settings";
        var schedule = java.util.Map.of("incrementalMs",120000,"fullMs",360000);
        send(viewer,"local",put(settings),schedule,403);
        send(admin,"other",put(settings),schedule,200);
        assertEquals(360000,send(admin,"other",get(settings),null,200).required("fullMs").longValue());
    }

    @Test
    void rolledBackJobProgressSendsNoLiveHintAndCommittedProgressNamesOnlyItsTenant() throws Exception {
        var p = producer();
        assertEquals(201,submit(p,record(p,1,"GENESIS")).code());
        var job = run(p,VerificationJobs.Kind.FULL).get("job_id");
        try (var listener = source.getConnection(); var sql = listener.createStatement();
             var writer = source.getConnection();
             var change = writer.prepareStatement("update verification_jobs set progress_seq=progress_seq+1 where id=?")) {
            sql.execute("listen ledgerlog_console");
            var pg = listener.unwrap(org.postgresql.PGConnection.class);
            writer.setAutoCommit(false);
            change.setObject(1,job);
            assertEquals(1,change.executeUpdate());
            assertEquals(0,pg.getNotifications(100).length);
            writer.rollback();
            assertEquals(0,pg.getNotifications(100).length);
            assertEquals(1,change.executeUpdate());
            writer.commit();
            var hints = pg.getNotifications(2000);
            assertEquals(1,hints.length);
            assertEquals(p.scope().organizationId(),hints[0].getParameter());
            sql.execute("unlisten ledgerlog_console");
        }
    }

    @Test
    void measureSearchIndexesOnTwelveThousandRecords() throws Exception {
        var p = producer();
        assertEquals(201,submit(p,record(p,1,"GENESIS")).code());
        tx.executeWithoutResult(t -> {
            db.update("""
                    insert into log_records(id,organization_id,application_pk,stream_pk,sequence_no,canonical_bytes,
                    signature,record_hash,previous_hash,key_id,source_time,level,event,payload)
                    select gen_random_uuid(),organization_id,application_pk,stream_pk,n,canonical_bytes,signature,
                    record_hash,record_hash,key_id,source_time+n*interval '1 second',level,
                    case when n=2345 then 'rareterm' else 'ordinary' end,jsonb_build_object('sample',n)
                    from log_records cross join generate_series(2,12001) n where stream_pk=? and sequence_no=1
                    """,p.pk());
            for (String index : java.util.List.of("record_text_search","record_payload_search"))
                db.queryForObject("select gin_clean_pending_list(?::regclass)",Integer.class,index);
            db.execute("analyze log_records");
            var shapes = java.util.Map.of("record_org_time","source_time >= timestamptz '2026-11-28T12:00:00Z'",
                    "record_text_search","to_tsvector('simple'::regconfig,event || ' ' || payload::text) @@ plainto_tsquery('simple','rareterm')",
                    "record_payload_search","payload @> '{\"sample\":2345}'::jsonb");
            shapes.forEach((index,predicate)->{
                var plan = String.join("\n",db.queryForList("explain (analyze,buffers) "+LogExplorer.SEARCH
                        +" and "+predicate+" order by r.source_time desc,r.id desc limit 101",String.class,"local"));
                System.out.println("Search fixture / "+index+"\n"+plan);
                assertTrue(plan.contains(index),plan);
            });
            t.setRollbackOnly();
        });
    }

    @Test
    void runtimeRoleCanAppendButCannotChangeSignedEvidenceOrOwnership() {
        for (String denied : new String[] {
                "update log_records set event='edited' where false",
                "delete from log_records where false",
                "update applications set organization_id='other' where false",
                "delete from registry_key_ranges where false"}) {
            var failure = assertThrows(DataAccessException.class, () -> tx.executeWithoutResult(t -> {
                db.execute("set local role ledgerlog_app");
                db.execute(denied);
            }));
            assertEquals("42501", ((SQLException) failure.getMostSpecificCause()).getSQLState());
        }
        tx.executeWithoutResult(t -> {
            db.execute("set local role ledgerlog_app");
            assertTrue(db.queryForObject("select has_table_privilege(current_user,'log_records','INSERT')", Boolean.class));
            db.execute("update applications set enabled=true where false");
        });
    }
}
