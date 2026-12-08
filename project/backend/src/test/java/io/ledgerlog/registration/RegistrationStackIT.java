package io.ledgerlog.registration;

import com.fasterxml.jackson.databind.*;
import io.ledgerlog.crypto.*;
import io.ledgerlog.protocol.*;
import io.ledgerlog.sdk.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.*;
import software.amazon.awssdk.auth.credentials.*;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit Docker-suite group. Uses only the private Compose network and synthetic test volumes. */
class RegistrationStackIT extends StackSession {
    @Test
    void archiveRoundTripChecksColdAndHotBoundaries(@TempDir Path dir) throws Exception {
        login();
        String name="archive-"+UUID.randomUUID();
        String app="applications/"+post("applications",Map.of("applicationId",name),201).required("id").asText();
        var stream=post(app+"/streams",Map.of("streamId","events"),201).required("id").asText();
        var pair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        post(app+"/keys",Map.of("streamId","events","keyId","producer","publicKey",
                Base64.getEncoder().encodeToString(pair.getPublic().getEncoded())),201);
        var token=post(app+"/credentials",Map.of("streamIds",List.of("events")),201).required("token").asText();
        var scope=new StreamScope(ORGANIZATION,name,"events");
        var config=new ProducerConfig(API.resolve("logs"),scope,"producer",(t,s,id)->pair.getPrivate(),token,
                dir.resolve("queue.sqlite"),10,Duration.ofSeconds(8));
        try (var sdk=new ProducerLogger(config)) {
            sdk.info("ARCHIVE_FIXTURE",Map.of("synthetic",true));
            assertTrue(sdk.flush(Duration.ofSeconds(15)));
            checkpoint(stream,1);
            sdk.info("ARCHIVE_FIXTURE",Map.of("synthetic",true));
            assertTrue(sdk.flush(Duration.ofSeconds(15)));
        }
        var range=Map.of("streamId",stream,"firstSequence",1,"lastSequence",1,"eligibleAfterMs",1);
        var first=post("archives",range,200);
        assertEquals(first,post("archives",range,200));
        String verifyFirst="archives/"+first.required("id").asText()+"/verify";
        assertTrue(post(verifyFirst,Map.of(),200).required("eligibleForRemoval").asBoolean());
        checkpoint(stream,2);
        var second=post("archives",Map.of("streamId",stream,"firstSequence",2,"lastSequence",2),200);
        assertFalse(post("archives/"+second.required("id").asText()+"/verify",Map.of(),200).required("eligibleForRemoval").asBoolean());
        post("archives",Map.of("streamId",stream,"firstSequence",1,"lastSequence",2),409);
        var receiptDir=Path.of("/run/test-archive-receipts",VerificationScope.key(scope));
        assertTrue(Files.exists(receiptDir.resolve("1.eligible.json")));
        assertFalse(Files.exists(receiptDir.resolve("2.eligible.json")));
        byte[] bundle=sendBytes("exports","POST",json.writeValueAsString(Map.of("archiveId",second.required("id").asText())),"application/json",200);
        Path output=System.getenv("LEDGERLOG_SUITE_SCOPE")==null ? dir : Files.createDirectories(Path.of("/reports",ORGANIZATION,"archive"));
        Files.write(output.resolve("segment.zip"),bundle);
        Files.copy(receiptDir.resolve("2.json"),output.resolve("checkpoints.json"));
        Files.write(output.resolve("trusted-keys.json"),json.writeValueAsBytes(Map.of(
                "registryKeyId",RegistryIdentity.KEY_ID,"registryKey",Files.readString(Path.of("/run/test-root/registry.spki")).strip(),
                "checkpointKeyId",CheckpointArchive.KEY_ID,"checkpointKey",Files.readString(Path.of("/run/test-root/checkpoint.spki")).strip())));
        var cli=new ProcessBuilder("java","-jar","/suite/libraries/archive/target/archive-0.1.0-cli.jar","verify",
                "--archive","segment.zip","--trusted-keys","trusted-keys.json","--checkpoints","checkpoints.json")
                .directory(output.toFile()).inheritIO().start();
        assertEquals(0,cli.waitFor());
        try (var conn=database()) {
            var db=jdbc(conn);
            var pk=UUID.fromString(stream);
            assertEquals(2,db.queryForObject("select count(*) from log_records where stream_pk=?",Integer.class,pk));
            // Only the fixture owner can simulate retention. The application never deletes a row.
            assertEquals(1,db.update("delete from log_records where stream_pk=? and sequence_no=1",pk));
            assertEquals("VERIFIED",post(verifyFirst,Map.of(),200).required("outcome").asText());
            db.update("update log_records set previous_hash=repeat('0',64) where stream_pk=? and sequence_no=2",pk);
            assertEquals("ARCHIVE_MISMATCH",post(verifyFirst,Map.of(),422).required("code").asText());
            assertEquals(1,db.update("delete from log_records where stream_pk=? and sequence_no=2",pk));
            assertEquals("ARCHIVE_MISMATCH",post(verifyFirst,Map.of(),422).required("code").asText());
        }
    }

    private void checkpoint(String stream,int sequence) throws Exception {
        var job=post("verification/jobs",Map.of("streamId",stream,"kind","FULL"),202);
        long deadline=System.nanoTime()+Duration.ofMinutes(1).toNanos();
        while (System.nanoTime()<deadline) {
            var result=send("verification/jobs/"+job.required("id").asText(),"GET",null,null,200).get("result");
            if (result!=null && !result.isNull()) {
                assertEquals("VERIFIED",result.required("outcome").asText());
                assertEquals(sequence,result.required("boundarySeq").asInt());
                return;
            }
            Thread.sleep(250);
        }
        fail("Timed out waiting for checkpoint");
    }
    @org.junit.jupiter.api.BeforeAll
    static void provisionRunMembership() throws Exception {
        if (System.getenv("LEDGERLOG_SUITE_SCOPE") == null) return; // Standalone host restart fixtures use the bootstrap tenant.
        try (var c=database()) {
            c.setAutoCommit(false);
            var db=jdbc(c);
            db.update("insert into organizations(id) values(?)",ORGANIZATION);
            assertEquals(1,db.update("insert into ledger_users(username,password_hash) select ?,password_hash from ledger_users where username='admin'",USER));
            db.update("insert into organization_members(organization_id,username,member_role) values(?,?,'ADMIN')",ORGANIZATION,USER);
            c.commit();
        }
    }
    @Test
    void sdkSubmissionThroughNginxAdvancesThePersistedHead(@TempDir Path dir) throws Exception {
        login();
        String name = System.getenv().getOrDefault("LEDGERLOG_VERIFY_APP","ingestion-" + UUID.randomUUID());
        String app = "applications/" + post("applications", Map.of("applicationId",name),201).required("id").asText();
        var stream = post(app+"/streams",Map.of("streamId","orders"),201);
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        post(app+"/keys",Map.of("streamId","orders","keyId","sdk-key","publicKey",
                Base64.getEncoder().encodeToString(pair.getPublic().getEncoded())),201);
        var issued = post(app+"/credentials",Map.of("streamIds",List.of("orders")),201);
        var config = new ProducerConfig(API.resolve("logs"),new StreamScope(ORGANIZATION,name,"orders"),"sdk-key",
                (t,s,k)->pair.getPrivate(),issued.required("token").asText(),dir.resolve("orders.sqlite"),10,Duration.ofSeconds(8));
        for (int run=1; run<=2; run++) {
            try (var sdk = new ProducerLogger(config)) {
                assertThrows(IllegalArgumentException.class, () -> sdk.info("BAD_INPUT", Map.of("value","bad\0text")));
                assertEquals(run - 1, sdk.status().assigned());
                sdk.info("ORDER_CREATED",Map.of("synthetic",true,"literalEscape","\\u0000"));
                assertTrue(sdk.flush(Duration.ofSeconds(20)));
                assertEquals(run,sdk.status().acknowledged());
            }
        }
        var request = HttpRequest.newBuilder(API.resolve("streams/"+stream.required("id").asText()+"/head"))
                .header("Authorization","Bearer "+issued.required("token").asText()).GET().build();
        var response = HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200,response.statusCode());
        assertEquals(2,json.readTree(response.body()).required("sequence").asLong());
        var job=post("verification/jobs",Map.of("streamId",stream.required("id").asText(),"kind","FULL"),202);
        long deadline=System.nanoTime()+Duration.ofSeconds(60).toNanos();
        JsonNode detail;
        do {
            detail=send("verification/jobs/"+job.required("id").asText(),"GET",null,null,200);
            if (detail.hasNonNull("result")) break;
            Thread.sleep(250);
        } while (System.nanoTime()<deadline);
        var result=detail.required("result");
        assertEquals("VERIFIED",result.required("outcome").asText());
        assertEquals(2,result.required("checkedCount").asInt());
        assertEquals(64,result.required("checkpointDigest").asText().length());
        var scope=new StreamScope(ORGANIZATION,name,"orders");
        var pin=Ed25519.decodePublicKey(Files.readString(Path.of("/run/test-root/checkpoint.spki")).strip());
        String reader=Files.readString(Path.of("/run/test-reader/storage.secret-key")).strip();
        try (var storage=S3Client.builder().endpointOverride(URI.create("http://minio:9000"))
                .region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("ledgerlog-runtime",reader))).build()) {
            var retained=new S3CheckpointObjects(storage,"ledgerlog-trust");
            var refs=retained.list("checkpoints/"+VerificationScope.path(scope)+"/");
            String expected=result.required("checkpointDigest").asText();
            var object=refs.stream().filter(ref->ref.key().endsWith("/2-"+expected+".json")).findFirst().orElseThrow();
            byte[] bytes=retained.read(object);
            assertEquals(expected,Sha256Hasher.hash(bytes));
            assertEquals(VerificationResult.VERIFIED,SignedDocuments.verify(DocumentType.STREAM_CHECKPOINT,bytes,
                    (type,s,key,seq)->s.equals(scope) && seq==2 && key.equals(CheckpointArchive.KEY_ID)?Optional.of(pin):Optional.empty()));
            assertEquals(json.readTree(response.body()).required("headHash"),json.readTree(bytes).required("latestHash"));
        }
    }

    @Test
    void registrationThroughNginxPublishesOneIndependentlyVerifiableFirstGrant() throws Exception {
        login();
        String externalId = System.getenv().getOrDefault("LEDGERLOG_RESTART_APP", "test-" + UUID.randomUUID());
        String app = "applications/" + post("applications", Map.of("applicationId", externalId), 201).required("id").asText();
        var stream = post(app + "/streams", Map.of("streamId", "payments"), 201);
        assertEquals(0, stream.required("sequence").asLong());
        assertEquals("GENESIS", stream.required("headHash").asText());
        var producer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic();
        var request = Map.of("streamId", "payments", "keyId", "producer-1",
                "publicKey", Base64.getEncoder().encodeToString(producer.getEncoded()));
        var key = post(app + "/keys", request, 201);
        assertEquals(key, post(app + "/keys", request, 200));
        assertEquals(key, send(app + "/keys?streamId=payments", "GET", null, null, 200).required(0));

        var issued = post(app + "/credentials", Map.of("streamIds", List.of("payments")), 201);
        var head = HttpRequest.newBuilder(API.resolve("streams/" + stream.required("id").asText() + "/head"))
                .timeout(Duration.ofSeconds(15)).header("Authorization", "Bearer " + issued.required("token").asText()).build();
        var machine = HttpClient.newHttpClient();
        var response = machine.send(head, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, response.statusCode());
        assertEquals("GENESIS", json.readTree(response.body()).required("headHash").asText());
        post(app + "/credentials/" + issued.required("id").asText() + "/revoke", Map.of(), 204);
        assertEquals(401, machine.send(head, HttpResponse.BodyHandlers.discarding()).statusCode());

        var replacement = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic();
        var rotated = post(app + "/keys", Map.of("streamId", "payments", "keyId", "producer-2",
                "publicKey", Base64.getEncoder().encodeToString(replacement.getEncoded()),
                "expectedVersion", 1, "expectedHead", 0), 200);
        var revoked = post(app + "/keys/producer-2/revoke", Map.of("streamId", "payments",
                "expectedVersion", 2, "expectedHead", 0), 200);
        var scope = new StreamScope(ORGANIZATION, externalId, "payments");
        var root = Ed25519.decodePublicKey(Files.readString(Path.of("/run/test-root/registry.spki")).strip());
        String reader = Files.readString(Path.of("/run/test-reader/storage.secret-key")).strip();
        try (var storage = S3Client.builder().endpointOverride(URI.create("http://minio:9000"))
                .region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("ledgerlog-runtime", reader))).build()) {
            var digests = List.of(key.required("manifestDigest").asText(), rotated.required("manifestDigest").asText(),
                    revoked.required("digest").asText());
            String previous = "GENESIS";
            for (int i = 0; i < digests.size(); i++) {
                int version = i + 1;
                byte[] bytes = storage.getObjectAsBytes(r -> r.bucket("ledgerlog-trust")
                        .key(S3RegistryStore.path(scope, version))).asByteArray();
                var manifest = SignedDocuments.openManifest(bytes, (p,s,id,v) -> RegistryIdentity.KEY_ID.equals(id) ?
                        Optional.of(root) : Optional.empty(), scope, version, digests.get(i));
                assertEquals(previous, manifest.previousHash());
                previous = Sha256Hasher.hash(bytes);
                if (version == 3) {
                    assertTrue(manifest.keys().isEmpty());
                } else {
                    assertEquals(1, manifest.keys().size());
                    assertEquals(version == 1 ? producer : replacement, manifest.keys().getFirst().publicKey());
                    assertEquals(1, manifest.keys().getFirst().fromSequence());
                }
            }
        }
    }
}
