package io.ledgerlog.registration;

import com.fasterxml.jackson.databind.JsonNode;
import io.ledgerlog.crypto.Sha256Hasher;
import io.ledgerlog.protocol.StreamScope;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.security.spec.NamedParameterSpec;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/** Linux Compose runner only. All writes are scoped to this test's newly registered stream. */
class ProcessRecoveryIT extends StackSession {
    private static final Path INTERRUPT = Path.of("/run/test-control/interrupt");
    private static final String STREAM = "orders";
    private record Queued(String id, String hash, byte[] wire) {}
    @FunctionalInterface interface Condition { boolean ready() throws Exception; }

    private static void await(String description, Condition check) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        do {
            if (check.ready()) return;
            Thread.sleep(150);
        } while (System.nanoTime() < deadline);
        fail("Timed out waiting for " + description);
    }

    @Test void migrationsProducerReplayWorkerTakeoverAndProtectedTail(@TempDir Path dir) throws Exception {
        login();
        String name = "recovery-" + UUID.randomUUID();
        String app = "applications/" + post("applications", Map.of("applicationId",name),201).required("id").asText();
        UUID stream = UUID.fromString(post(app+"/streams",Map.of("streamId",STREAM),201).required("id").asText());
        var random = SecureRandom.getInstance("SHA1PRNG");
        random.setSeed(70001L); // Reproducible public fixture key, confined to this test organization/stream.
        var generator = KeyPairGenerator.getInstance("Ed25519");
        generator.initialize(NamedParameterSpec.ED25519,random);
        var pair = generator.generateKeyPair();
        var encoder = Base64.getEncoder();
        String publicKey = encoder.encodeToString(pair.getPublic().getEncoded());
        Files.writeString(dir.resolve("producer.keys"),encoder.encodeToString(pair.getPrivate().getEncoded())+"\n"+publicKey+"\n");
        post(app+"/keys",Map.of("streamId",STREAM,"keyId","demo-key-1","publicKey",publicKey),201);
        String token = post(app+"/credentials",Map.of("streamIds",List.of(STREAM)),201).required("token").asText();
        Files.writeString(dir.resolve("producer.token"),token);
        try (var connection = database()) {
            var db = jdbc(connection);
            try (var scripts = Files.walk(Path.of("src/main/resources/db"))) {
                var migrations = scripts.map(p -> p.getFileName().toString()).filter(n -> n.matches("V[0-9]+__.*\\.sql"))
                        .sorted(Comparator.comparingInt(n -> Integer.parseInt(n.substring(1,n.indexOf("__"))))).toList();
                assertFalse(migrations.isEmpty());
                assertEquals(migrations, db.queryForList("select script from flyway_schema_history where type='SQL' and success order by installed_rank",String.class));
            }
            var queued = recoverProducer(dir,name,stream,token,db);
            String scope = VerificationScope.key(new StreamScope(ORGANIZATION,name,STREAM));
            var result = scan(stream);
            assertEquals("VERIFIED",result.required("outcome").asText());
            String checkpoint = result.required("checkpointDigest").asText();
            recoverWorker(db,scope);
            assertEquals(checkpoint,db.queryForObject("select digest from integrity_checkpoints where scope_key=? and sequence_no=3",String.class,scope));

            connection.setAutoCommit(false);
            assertEquals(1,db.update("delete from log_records where stream_pk=? and sequence_no=3",stream));
            assertEquals(1,db.update("update stream_heads set sequence_no=2,head_hash=? where stream_pk=?",
                    queued.get(1).hash(),stream));
            connection.commit();
            connection.setAutoCommit(true);
            var damaged = scan(stream);
            assertEquals("CHECKPOINT_MISMATCH",damaged.required("outcome").asText());
            assertEquals(3,damaged.required("failureSeq").asLong());
            assertEquals(1,db.queryForObject("select count(*) from integrity_violations where scope_key=? and category='CHECKPOINT_MISMATCH' and cleared_ms is null",Integer.class,scope));
        }
    }

    private JsonNode scan(UUID stream) throws Exception {
        String job = post("verification/jobs",Map.of("streamId",stream,"kind","FULL"),202).required("id").asText();
        String path = "verification/jobs/"+job;
        await("full scan result",() -> send(path,"GET",null,null,200).hasNonNull("result"));
        return send(path,"GET",null,null,200).required("result");
    }

    private Process demo(Path dir,String name,boolean offline) throws Exception {
        var process = new ProcessBuilder("java","-cp","/suite/demo/target/classes:"+System.getProperty("surefire.test.class.path"),
                "io.ledgerlog.demo.DemoProducer","run");
        var env = process.environment();
        env.put("DEMO_STATE",dir.toString()); env.put("DEMO_APPLICATION",name); env.put("DEMO_STREAMS",STREAM);
        env.put("DEMO_ORGANIZATION",ORGANIZATION);
        env.put("DEMO_EVENTS",offline ? "2" : "1"); env.put("DEMO_RATE","20");
        env.put("DEMO_ENDPOINT",offline ? "http://127.0.0.1:1/unavailable" : API.resolve("logs").toString());
        return process.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.INHERIT).start();
    }

    private List<Queued> recoverProducer(Path dir,String name,UUID stream,String token,JdbcTemplate db) throws Exception {
        Path queue = dir.resolve(Sha256Hasher.hash(STREAM.getBytes(java.nio.charset.StandardCharsets.UTF_8))+".sqlite");
        Process child = demo(dir,name,true);
        try {
            await("two committed SQLite entries before termination",() -> {
                assertTrue(child.isAlive(),"Offline producer exited before interruption");
                if (!Files.isRegularFile(queue)) return false;
                try (var c = DriverManager.getConnection("jdbc:sqlite:"+queue)) {
                    var sqlite = jdbc(c);
                    return sqlite.queryForObject("select count(*) from sqlite_master where name='pending'",Integer.class)==1
                            && sqlite.queryForObject("select count(*) from pending",Integer.class)==2;
                }
            });
        } finally {
            child.destroyForcibly();
            assertTrue(child.waitFor(10,TimeUnit.SECONDS));
        }
        List<Queued> original;
        try (var c = DriverManager.getConnection("jdbc:sqlite:"+queue)) {
            original = jdbc(c).query("select id,hash,wire from pending order by seq",
                    (r,n) -> new Queued(r.getString(1),r.getString(2),r.getBytes(3)));
        }
        assertEquals(2,original.size());
        assertEquals(0,db.queryForObject("select sequence_no from stream_heads where stream_pk=?",Long.class,stream));
        Process next = demo(dir,name,false);
        try {
            assertTrue(next.waitFor(60,TimeUnit.SECONDS),"Replacement producer did not drain the queue");
            assertEquals(0,next.exitValue());
        } finally { if (next.isAlive()) {next.destroyForcibly(); next.waitFor(10,TimeUnit.SECONDS);} }
        for (var record : original) {
            assertEquals(record.hash(),db.queryForObject("select record_hash from log_records where stream_pk=? and id=?",
                    String.class,stream,UUID.fromString(record.id())));
            var replay = HttpRequest.newBuilder(API.resolve("logs")).timeout(Duration.ofSeconds(10))
                    .header("Content-Type","application/json").header("Authorization","Bearer "+token)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(record.wire())).build();
            var receipt = HttpClient.newHttpClient().send(replay,HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200,receipt.statusCode());
            assertEquals("DUPLICATE",json.readTree(receipt.body()).required("status").asText());
        }
        assertEquals(3,db.queryForObject("select count(*) from log_records where stream_pk=?",Integer.class,stream));
        assertEquals(3,db.queryForObject("select sequence_no from stream_heads where stream_pk=?",Long.class,stream));
        return original;
    }

    private void recoverWorker(JdbcTemplate db,String scope) throws Exception {
        UUID job = UUID.randomUUID();
        try (var blocker = database()) {
            blocker.setAutoCommit(false);
            var locked = jdbc(blocker);
            await("idle fixture stream",() -> {
                locked.queryForObject("select scope_key from verification_streams where scope_key=? for no key update",String.class,scope);
                if (locked.queryForObject("select count(*) from verification_jobs where scope_key=? and state in ('PENDING','RETRYING','RUNNING')",Integer.class,scope)==0)
                    return true;
                blocker.rollback();
                return false;
            });
            // The finalizer needs the scope row. A foreign-key check for this ticket remains compatible.
            db.update("insert into verification_jobs(id,scope_key,kind,state,created_ms,due_ms) values(?,?,'FULL','PENDING',0,-1)",job,scope);
            await("worker claim",() -> "RUNNING".equals(db.queryForObject("select state from verification_jobs where id=?",String.class,job)));
            UUID lease = db.queryForObject("select token from verification_jobs where id=?",UUID.class,job);
            Path request = Files.createTempFile(INTERRUPT.getParent(),"request-",".tmp");
            try {
                Files.writeString(request,"interrupt\n");
                Files.setPosixFilePermissions(request,PosixFilePermissions.fromString("rw-rw-rw-"));
                Files.move(request,INTERRUPT,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                await("worker process termination",() -> Files.readString(INTERRUPT).strip().equals("terminated"));
                assertEquals(lease,db.queryForObject("select token from verification_jobs where id=? and state='RUNNING' and attempts=1",UUID.class,job));
                assertEquals(0,db.queryForObject("select count(*) from verification_results where job_id=?",Integer.class,job));
            } finally {
                Files.deleteIfExists(request);
                Files.deleteIfExists(INTERRUPT);
                blocker.rollback();
            }
        }
        await("replacement worker result",() -> "COMPLETED".equals(db.queryForObject("select state from verification_jobs where id=?",String.class,job)));
        assertEquals(2,db.queryForObject("select attempts from verification_jobs where id=?",Integer.class,job));
        assertEquals("VERIFIED",db.queryForObject("select outcome from verification_results where job_id=? and checked_count=3",String.class,job));
    }
}
