package io.ledgerlog.registration;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import io.ledgerlog.protocol.*;
import io.ledgerlog.sdk.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** The native H2 and deferred PostgreSQL registration suites both exercise real HTTP ingestion. */
abstract class IngestionContract {
    @Autowired private AdminRegistration admin;
    @Autowired private ProducerCredentials credentials;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;
    @LocalServerPort private int port;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    record Producer(UUID app, UUID pk, StreamScope scope, String token, KeyPair pair) {}
    record Reply(int code, JsonNode body) {}

    Producer producer() throws Exception {
        var app = admin.createApplication("admin","local","sdk-"+UUID.randomUUID());
        return stream(app.id(),app.applicationId(),"orders");
    }

    private Producer stream(UUID app, String name, String stream) throws Exception {
        var pk = admin.createStream("admin","local",app,stream).id();
        var token = credentials.issue("admin","local",app,List.of(stream)).token();
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        admin.firstKey("admin","local",app,stream,"k1",encoded(pair));
        return new Producer(app,pk,new StreamScope("local",name,stream),token,pair);
    }
    private static String encoded(KeyPair pair) { return Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()); }
    private URI endpoint() { return URI.create("http://127.0.0.1:"+port+"/api/v1/logs"); }
    byte[] sign(Producer p, long seq, String prev, String keyId, KeyPair pair, UUID id) throws Exception {
        var body = mapper.createObjectNode().put("id",id.toString()).put("schemaVersion",1)
                .put("organizationId","local").put("applicationId",p.scope().applicationId()).put("streamId",p.scope().streamId())
                .put("sequence",seq).put("previousHash",prev).put("timestamp","2026-11-28T12:00:00.123Z")
                .put("keyId",keyId).put("level","INFO").put("event","ORDER_CREATED");
        body.putObject("payload").put("units",2).put("currency","€");
        return SignedDocuments.sign(DocumentType.RECORD,mapper.writeValueAsBytes(body),(t,s,k)->pair.getPrivate());
    }
    byte[] record(Producer p, long seq, String prev) throws Exception {
        return sign(p,seq,prev,"k1",p.pair(),UUID.randomUUID());
    }
    String hash(byte[] wire) { return SignedDocuments.readRecord(wire).hash(); }
    private byte[] batch(byte[]... wires) throws Exception {
        var body = mapper.createObjectNode();
        var records = body.putArray("records");
        for (byte[] wire : wires) records.add(mapper.readTree(wire));
        return mapper.writeValueAsBytes(body);
    }
    Reply submit(Producer p, byte[] body) throws Exception { return post(p,"",body); }
    private Reply post(Producer p, String suffix, byte[] body) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(endpoint()+suffix)).timeout(Duration.ofSeconds(10))
                .header("Content-Type","application/json");
        if (p != null) req.header("Authorization","Bearer "+p.token());
        var res = client.send(req.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),HttpResponse.BodyHandlers.ofByteArray());
        return new Reply(res.statusCode(),mapper.readTree(res.body()));
    }
    private long head(Producer p) { return jdbc.queryForObject("select sequence_no from stream_heads where stream_pk=?",Long.class,p.pk()); }
    private long rows(Producer p) { return jdbc.queryForObject("select count(*) from log_records where stream_pk=?",Long.class,p.pk()); }

    @Test
    void signedIngestionValidatesEvidenceAndPersistsMatchingProjections() throws Exception {
        var p = producer();
        var one = record(p,1,"GENESIS");
        assertEquals(401,post(null,"",one).code());
        assertEquals(403,post(producer(),"",one).code());
        assertEquals(400,post(p,"","{".getBytes()).code());
        assertEquals(413,post(p,"",new byte[65537]).code());
        var repeated = new byte[501][];
        Arrays.fill(repeated,one);
        assertEquals(413,post(p,"/batch",batch(repeated)).code());
        assertEquals(400,post(p,"/batch","{\"records\":[]}".getBytes()).code());
        assertEquals(422,post(p,"",sign(p,1,"GENESIS","k2",p.pair(),UUID.randomUUID())).code());
        var altered = (com.fasterxml.jackson.databind.node.ObjectNode)mapper.readTree(one);
        altered.put("event","OTHER");
        assertEquals(422,post(p,"",mapper.writeValueAsBytes(altered)).code());
        altered.put("event","ORDER_CREATED").put("signature",Base64.getEncoder().encodeToString(new byte[64]));
        assertEquals(422,post(p,"",mapper.writeValueAsBytes(altered)).code());
        assertEquals(0,head(p));
        var accepted = post(p,"",one);
        assertEquals(201,accepted.code());
        assertEquals("ACCEPTED",accepted.body().required("status").asText());
        var wire = SignedDocuments.readRecord(one);
        jdbc.queryForObject("""
                select canonical_bytes,signature,record_hash,previous_hash,level,event,key_id,source_time,
                       cast(payload as varchar),organization_id,application_pk,sequence_no,id from log_records where stream_pk=?
                """,(r,n)-> {
            assertArrayEquals(wire.canonicalBytes(),r.getBytes(1));
            assertArrayEquals(Base64.getDecoder().decode(wire.signature()),r.getBytes(2));
            assertEquals(wire.hash(),r.getString(3));
            assertEquals("GENESIS",r.getString(4));
            assertEquals("INFO",r.getString(5));
            assertEquals("ORDER_CREATED",r.getString(6));
            assertEquals("k1",r.getString(7));
            assertEquals(Instant.parse("2026-11-28T12:00:00.123Z"),r.getObject(8,OffsetDateTime.class).toInstant());
            try { assertEquals(wire.body().get("payload"),mapper.readTree(r.getString(9))); }
            catch (java.io.IOException invalid) { throw new AssertionError(invalid); }
            assertEquals("local",r.getString(10));
            assertEquals(p.app(),r.getObject(11,UUID.class));
            assertEquals(1,r.getLong(12));
            assertEquals(accepted.body().get("recordId").textValue(),r.getString(13));
            return 1;
        },p.pk());
        assertEquals(409,post(p,"",record(p,2,"f".repeat(64))).code());
        var gap = post(p,"",record(p,3,hash(one)));
        assertEquals(409,gap.code());
        assertEquals(hash(one),gap.body().required("expectedPreviousHash").asText());
        assertEquals(2,gap.body().required("expectedSequence").asLong());
        assertEquals(409,post(p,"",record(p,1,"GENESIS")).code());
        var replacement = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        admin.rotate("admin","local",p.app(),"orders","k2",encoded(replacement),1,1);
        assertEquals(200,post(p,"",one).code());
        assertEquals(422,post(p,"",record(p,2,hash(one))).code());
        byte[] two = sign(p,2,hash(one),"k2",replacement,UUID.randomUUID());
        assertEquals(201,post(p,"",two).code());
        admin.revoke("admin","local",p.app(),"orders","k2",2,2);
        assertEquals(200,post(p,"",two).code());
        assertEquals(422,post(p,"",sign(p,3,hash(two),"k2",replacement,UUID.randomUUID())).code());
        assertEquals(2,rows(p));
        admin.setEnabled("admin","local",p.app(),false);
        assertEquals(403,post(p,"",two).code());
        admin.setEnabled("admin","local",p.app(),true);
        var credentialId = credentials.list("admin","local",p.app()).getFirst().id();
        credentials.revoke("admin","local",p.app(),credentialId);
        assertEquals(401,post(p,"",two).code());
    }

    @Test
    void batchesCommitOnlyAnOrderedSuffixAndRollbackOnLateFailure() throws Exception {
        var p = producer();
        var one = record(p,1,"GENESIS");
        var two = record(p,2,hash(one));
        var three = record(p,3,hash(two));
        var bad = sign(p,3,hash(two),"k1",KeyPairGenerator.getInstance("Ed25519").generateKeyPair(),UUID.randomUUID());
        assertEquals(422,post(p,"/batch",batch(one,two,bad)).code());
        assertEquals(0,rows(p));
        assertEquals(0,head(p));
        UUID reused = UUID.fromString(mapper.readTree(one).get("id").asText());
        assertEquals(409,post(p,"/batch",batch(one,sign(p,2,hash(one),"k1",p.pair(),reused))).code());
        assertEquals(0,rows(p));
        assertEquals(0,head(p));
        assertEquals(400,post(p,"/batch",batch(one,record(producer(),1,"GENESIS"))).code());
        assertEquals(409,post(p,"/batch",batch(one,three)).code());
        assertEquals(201,post(p,"",one).code());
        var result = post(p,"/batch",batch(one,two,three));
        assertEquals(201,result.code());
        assertEquals(2,result.body().required("accepted").intValue());
        assertEquals(1,result.body().required("duplicates").intValue());
        assertEquals(hash(three),result.body().required("headHash").textValue());
        assertEquals(200,post(p,"/batch",batch(one,two,three)).code());
        var other = stream(p.app(),p.scope().applicationId(),"inventory");
        var collision = sign(other,1,"GENESIS","k1",other.pair(),UUID.fromString(mapper.readTree(one).get("id").asText()));
        assertEquals(409,post(other,"",collision).code());
        assertEquals(0,head(other));
        assertEquals(3,head(p));
    }

    @Test
    void concurrentSubmissionsSerializeOneStreamAndLeaveOtherStreamsIndependent() throws Exception {
        var p = producer();
        var other = stream(p.app(),p.scope().applicationId(),"payments");
        byte[] a = record(p,1,"GENESIS"), b = record(p,1,"GENESIS");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new CountDownLatch(1);
            var first = pool.submit(()-> { start.await(); return post(p,"",a).code(); });
            var second = pool.submit(()-> { start.await(); return post(p,"",b).code(); });
            start.countDown();
            assertEquals(Set.of(201,409),Set.of(first.get(10,TimeUnit.SECONDS),second.get(10,TimeUnit.SECONDS)));
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var lock = pool.submit(()->transactions.executeWithoutResult(tx -> {
                jdbc.queryForObject("select sequence_no from stream_heads where stream_pk=? for update",Long.class,p.pk());
                locked.countDown();
                try { release.await(12,TimeUnit.SECONDS); } catch (InterruptedException e) { throw new AssertionError(e); }
            }));
            try {
                assertTrue(locked.await(5,TimeUnit.SECONDS));
                assertEquals(201,post(other,"",record(other,1,"GENESIS")).code());
            } finally { release.countDown(); }
            lock.get(5,TimeUnit.SECONDS);
        }
        assertEquals(1,head(p));
        assertEquals(1,head(other));
    }

    @Test
    void sdkRestartsAfterLostCommittedAcknowledgmentAndContinuesTheSameChain(@TempDir Path dir) throws Exception {
        var p = producer();
        var lost = new CountDownLatch(1);
        var proxy = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var seen = new java.util.concurrent.atomic.AtomicReference<byte[]>();
        proxy.createContext("/logs",ex -> {
            try (ex) {
                var wire = ex.getRequestBody().readAllBytes();
                var forwarded = HttpRequest.newBuilder(endpoint()).header("Authorization",ex.getRequestHeaders().getFirst("Authorization"))
                        .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(wire)).build();
                var res = client.send(forwarded,HttpResponse.BodyHandlers.discarding());
                if (res.statusCode()==201) { seen.set(wire); lost.countDown(); }
                ex.sendResponseHeaders(503,-1);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        proxy.start();
        Path file = dir.resolve("queue.sqlite");
        try {
            var original = new ProducerConfig(URI.create("http://127.0.0.1:"+proxy.getAddress().getPort()+"/logs"),
                    p.scope(),"k1",(t,s,k)->p.pair().getPrivate(),p.token(),file,10,Duration.ofSeconds(5));
            try (var sdk = new ProducerLogger(original)) {
                sdk.info("PAYMENT_PROCESSED",Map.of("amount",1200));
                assertTrue(lost.await(8,TimeUnit.SECONDS));
                assertEquals(1,sdk.status().pending());
            }
        } finally { proxy.stop(0); }
        var resumed = new ProducerConfig(endpoint(),p.scope(),"k1",(t,s,k)->p.pair().getPrivate(),p.token(),file,10,Duration.ofSeconds(5));
        try (var sdk = new ProducerLogger(resumed)) {
            assertTrue(sdk.flush(Duration.ofSeconds(10)));
            assertEquals(1,rows(p));
            sdk.info("SHIPMENT_DISPATCHED",Map.of("units",1));
            assertTrue(sdk.flush(Duration.ofSeconds(10)));
        }
        assertEquals(2,head(p));
        assertEquals(hash(seen.get()),jdbc.queryForObject("select previous_hash from log_records where stream_pk=? and sequence_no=2",String.class,p.pk()));
    }
}
