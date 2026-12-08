package io.ledgerlog.registration;

import io.ledgerlog.crypto.Sha256Hasher;
import io.ledgerlog.protocol.SignedDocuments;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static io.ledgerlog.registration.VerificationJobs.Kind.*;

abstract class VerificationContract extends IngestionContract {
    @Autowired private JdbcTemplate sql;
    @Autowired VerificationJobs queue;
    @Autowired VerificationExecution worker;
    @Autowired private HistoryScanner scanner;
    @Autowired private VerificationFinalizer finish;
    @Autowired private CheckpointArchive archive;
    @Autowired private MemoryCheckpoints objects;
    @Autowired private Environment env;
    @Autowired private AdminRegistration registration;
    @Autowired private AdminWorkflowTest.MemoryStore registryObjects;

    void initializeWitness() throws Exception {
        new CheckpointBootstrap(sql,path("checkpoint.identity-file"),path("checkpoint.root-file"),path("checkpoint.witness-dir")).run(null);
    }
    private Path path(String name) { return Path.of(env.getRequiredProperty(name)); }
    private byte[] append(Producer p,long seq,String previous) throws Exception {
        var wire=record(p,seq,previous);
        assertEquals(201,submit(p,wire).code()); return wire;
    }
    private VerificationJobs.Ticket claim(UUID id) {
        var ticket=queue.claim("test-worker").orElseThrow();
        assertEquals(id,ticket.id()); return ticket;
    }
    Map<String,Object> run(Producer p,VerificationJobs.Kind kind) {
        var id=queue.enqueue(p.scope(),kind,null);
        worker.execute(claim(id));
        return sql.queryForMap("select * from verification_results where job_id=?",id);
    }
    private void expect(String outcome,Producer p,VerificationJobs.Kind kind) {
        assertEquals(outcome,run(p,kind).get("outcome"));
    }
    private String objectKey(Producer p) {
        return sql.queryForObject("select object_key from integrity_checkpoints where scope_key=?",String.class,VerificationScope.key(p.scope()));
    }

    @Test void schedulerDiscoversStreamsDetectsDamageAndAvoidsDuplicateWindows() throws Exception {
        var p=producer(); append(p,1,"GENESIS");
        sql.update("update log_records set event='ALTERED' where stream_pk=?",p.pk());
        long damageAt=queue.now();
        try {
            worker.schedule(); worker.schedule();
            var ids=sql.queryForList("select id from verification_jobs where scope_key=? and window_no is not null",
                    UUID.class,VerificationScope.key(p.scope()));
            assertEquals(2,ids.size());
            for (UUID id:ids) {
                sql.update("update verification_jobs set due_ms=0 where id=?",id);
                worker.execute(claim(id));
                var result=sql.queryForMap("select * from verification_results where job_id=?",id);
                assertEquals("PROJECTION_MISMATCH",result.get("outcome"));
                assertEquals(1L,result.get("checked_count")); assertEquals(1L,result.get("failure_seq"));
                System.out.printf("Scheduler fixture: range 1..1, first failure 1, damage to observation %d ms%n",
                        ((Number)result.get("end_ms")).longValue()-damageAt);
            }
        } finally {
            sql.update("update verification_jobs set state='CANCELLED' where window_no is not null and state='PENDING'");
        }
    }

    @Test void expiredFinalAttemptBecomesInconclusiveAndObsoleteHeartbeatsCannotReviveIt() throws Exception {
        var p=producer(); var id=queue.enqueue(p.scope(),FULL,null);
        for (int attempt=1;attempt<=5;attempt++) {
            var t=claim(id);
            assertEquals(attempt,t.attempt());
            queue.heartbeat(t,3); queue.renew(t);
            assertEquals(3L,sql.queryForObject("select progress_seq from verification_jobs where id=?",Long.class,id));
            sql.update("update verification_jobs set lease_ms=0 where id=?",id);
            assertThrows(VerificationJobs.LostLease.class,()->queue.heartbeat(t,4));
        }
        assertTrue(queue.claim("replacement").isEmpty());
        assertEquals("FAILED",sql.queryForObject("select state from verification_jobs where id=?",String.class,id));
        assertEquals("INCONCLUSIVE",sql.queryForObject("select outcome from verification_results where job_id=?",String.class,id));
    }

    @Test void simultaneousWorkersClaimOnceAndShutdownReleasesTheLease() throws Exception {
        var p=producer(); var id=queue.enqueue(p.scope(),FULL,null);
        var start=new CountDownLatch(1);
        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var workers=List.of("first","second").stream().map(owner->pool.submit(()->{
                start.await(); return queue.claim(owner);
            })).toList();
            start.countDown();
            var claims=new ArrayList<VerificationJobs.Ticket>();
            for (var future:workers) future.get(5,TimeUnit.SECONDS).ifPresent(claims::add);
            assertEquals(1,claims.size()); assertEquals(id,claims.getFirst().id());
            queue.release(sql.queryForObject("select owner_id from verification_jobs where id=?",String.class,id));
            assertThrows(VerificationJobs.LostLease.class,()->queue.heartbeat(claims.getFirst(),0));
            worker.execute(claim(id));
            assertEquals("VERIFIED",sql.queryForObject("select outcome from verification_results where job_id=?",String.class,id));
        }
    }

    @Test void checkpointsBindFullAndIncrementalRangesAndFlagRevokedHistoricalKeys() throws Exception {
        var p=producer(); var first=append(p,1,"GENESIS"); var second=append(p,2,hash(first));
        var full=run(p,FULL);
        assertEquals("VERIFIED",full.get("outcome")); assertEquals(2L,full.get("checked_count"));
        assertEquals(Sha256Hasher.hash(objects.data.get(objectKey(p))),full.get("checkpoint_digest"));
        append(p,3,hash(second));
        registration.revoke("admin","local",p.app(),p.scope().streamId(),"k1",1,3);
        var tail=run(p,INCREMENTAL);
        assertEquals("VERIFIED",tail.get("outcome")); assertEquals(2L,tail.get("from_seq")); assertEquals(3L,tail.get("boundary_seq"));
        assertEquals(2L,tail.get("revoked_count")); assertEquals(2L,tail.get("registry_version"));
        assertEquals(3L,run(p,FULL).get("revoked_count"));
    }

    @Test void scheduledScansDetectProjectionDamageAndDeduplicateAcrossObservations() throws Exception {
        var p=producer(); var one=append(p,1,"GENESIS"); append(p,2,hash(one));
        sql.update("update log_records set event='DIFFERENT' where stream_pk=? and sequence_no=1",p.pk());
        long window=queue.now()/300000;
        var id=queue.enqueue(p.scope(),INCREMENTAL,window);
        assertEquals(id,queue.enqueue(p.scope(),INCREMENTAL,window));
        worker.execute(claim(id));
        expect("PROJECTION_MISMATCH",p,FULL);
        var incident=sql.queryForMap("select * from integrity_violations where scope_key=?",VerificationScope.key(p.scope()));
        assertEquals(2L,incident.get("observations")); assertEquals(1L,incident.get("sequence_no"));
        sql.update("update integrity_violations set status='CLOSED' where id=?",incident.get("id"));
        sql.update("update log_records set event='ORDER_CREATED' where stream_pk=?",p.pk());
        expect("INCONCLUSIVE",p,INCREMENTAL);
        assertEquals(0,sql.queryForObject("select count(*) from integrity_checkpoints where scope_key=?",Integer.class,VerificationScope.key(p.scope())));
        expect("VERIFIED",p,FULL);
        assertNotNull(sql.queryForMap("select cleared_ms from integrity_violations where id=?",incident.get("id")).get("cleared_ms"));
    }

    @Test void detectsAlteredPayloadSignatureHashAndInteriorDeletion() throws Exception {
        var p=producer(); var one=append(p,1,"GENESIS"); var two=append(p,2,hash(one)); append(p,3,hash(two));
        var original=SignedDocuments.readRecord(two);
        String where=" where stream_pk=? and sequence_no=2";
        sql.update("update log_records set canonical_bytes=?"+where,SignedDocuments.readRecord(one).canonicalBytes(),p.pk());
        expect("HASH_MISMATCH",p,FULL);
        sql.update("update log_records set canonical_bytes=?,signature=?"+where,original.canonicalBytes(),new byte[64],p.pk());
        expect("INVALID_SIGNATURE",p,FULL);
        sql.update("update log_records set signature=?,record_hash=?"+where,Base64.getDecoder().decode(original.signature()),"a".repeat(64),p.pk());
        expect("HASH_MISMATCH",p,FULL);
        sql.update("update log_records set record_hash=?,payload='{}'"+where,original.hash(),p.pk());
        expect("PROJECTION_MISMATCH",p,FULL);
        sql.update("delete from log_records"+where,p.pk());
        var result=run(p,FULL); assertEquals("MISSING_RECORD",result.get("outcome")); assertEquals(2L,result.get("failure_seq"));
    }

    @Test void retainedBoundaryDetectsTailTruncationAndDeletionOfTheEntireStream() throws Exception {
        var p=producer(); var one=append(p,1,"GENESIS"); append(p,2,hash(one));
        expect("VERIFIED",p,FULL);
        sql.update("delete from log_records where stream_pk=? and sequence_no=2",p.pk());
        sql.update("update stream_heads set sequence_no=1,head_hash=? where stream_pk=?",hash(one),p.pk());
        expect("CHECKPOINT_MISMATCH",p,INCREMENTAL);
        sql.update("delete from stream_heads where stream_pk=?",p.pk());
        sql.update("delete from log_records where stream_pk=?",p.pk());
        sql.update("delete from credential_streams where stream_pk=?",p.pk());
        sql.update("delete from producer_keys where stream_pk=?",p.pk());
        sql.update("delete from log_streams where id=?",p.pk());
        assertTrue(archive.witnessedScopes().contains(p.scope()));
        expect("MISSING_RECORD",p,FULL);
    }

    @Test void missingRetainedVersionAndDatabaseKeySubstitutionFailClosed() throws Exception {
        var p=producer(); append(p,1,"GENESIS"); expect("VERIFIED",p,FULL);
        var key=objectKey(p); var original=objects.data.remove(key);
        sql.update("delete from integrity_checkpoints where scope_key=?",VerificationScope.key(p.scope()));
        expect("INCONCLUSIVE",p,INCREMENTAL);
        assertFalse(objects.data.containsKey(key)); objects.data.put(key,original);
        expect("VERIFIED",p,FULL);
        var replacement=producer();
        sql.update("update producer_keys set public_key=? where stream_pk=?",
                Base64.getEncoder().encodeToString(replacement.pair().getPublic().getEncoded()),p.pk());
        expect("INCONCLUSIVE",p,FULL);
    }

    @Test void checkpointOutageAndRollbackOfAnObservedRegistryCannotCreateANewBaseline() throws Exception {
        var p=producer(); var one=append(p,1,"GENESIS");
        expect("VERIFIED",p,FULL);
        append(p,2,hash(one));
        objects.onList.set(()->{throw new IllegalStateException("Fixture store unavailable");});
        expect("INCONCLUSIVE",p,INCREMENTAL);
        assertEquals(1L,sql.queryForObject("select max(sequence_no) from integrity_checkpoints where scope_key=?",
                Long.class,VerificationScope.key(p.scope())));
        registration.revoke("admin","local",p.app(),p.scope().streamId(),"k1",1,2);
        expect("VERIFIED",p,FULL);
        registryObjects.later.get(p.scope()).remove(2L);
        sql.update("delete from registry_key_ranges where stream_pk=?",p.pk());
        sql.update("delete from registry_updates where stream_pk=?",p.pk());
        expect("INCONCLUSIVE",p,FULL);
    }

    @Test void rejectedSignedAlternativeAtAnOccupiedSequencePreservesConflictEvidence() throws Exception {
        var p=producer(); append(p,1,"GENESIS");
        var other=record(p,1,"GENESIS");
        assertEquals(409,submit(p,other).code());
        assertEquals(409,submit(p,other).code());
        var evidence=sql.queryForMap("select * from integrity_violations where scope_key=?",VerificationScope.key(p.scope()));
        assertEquals("CONFLICTING_RECORD",evidence.get("category")); assertEquals(2L,evidence.get("observations"));
        assertTrue(evidence.get("evidence").toString().contains(hash(other)));
        assertEquals(1L,run(p,FULL).get("checked_count"));
    }

    @Test void historicalScanDistinguishesBrokenLinksUnknownKeysAndOutOfRangeKeys() throws Exception {
        var p=producer(); var one=append(p,1,"GENESIS"); var two=append(p,2,hash(one));
        var id=UUID.fromString(SignedDocuments.readRecord(two).body().required("id").asText());
        var next=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        registration.rotate("admin","local",p.app(),p.scope().streamId(),"next",
                Base64.getEncoder().encodeToString(next.getPublic().getEncoded()),1,2);
        for (var category:List.of("BROKEN_CHAIN","UNKNOWN_KEY","UNAUTHORIZED_KEY")) {
            String previous=category.equals("BROKEN_CHAIN")?"a".repeat(64):hash(one);
            String key=switch (category) {case "BROKEN_CHAIN" -> "k1"; case "UNKNOWN_KEY" -> "missing"; default -> "next";};
            var wire=SignedDocuments.readRecord(sign(p,2,previous,key,key.equals("k1")?p.pair():next,id));
            sql.update("""
                    update log_records set canonical_bytes=?,record_hash=?,signature=?,previous_hash=?,key_id=?
                    where stream_pk=? and sequence_no=2
                    """,wire.canonicalBytes(),wire.hash(),Base64.getDecoder().decode(wire.signature()),previous,key,p.pk());
            expect(category,p,FULL);
        }
    }

    @Test void fullScanRevisitsProjectionBeforeTheIncrementalAnchor() throws Exception {
        var p=producer(); var one=append(p,1,"GENESIS"); append(p,2,hash(one)); expect("VERIFIED",p,FULL);
        sql.update("update log_records set level='WARN' where stream_pk=? and sequence_no=1",p.pk());
        var tail=run(p,INCREMENTAL);
        assertEquals("VERIFIED",tail.get("outcome")); assertEquals(2L,tail.get("from_seq")); assertEquals(1L,tail.get("checked_count"));
        var full=run(p,FULL); assertEquals("PROJECTION_MISMATCH",full.get("outcome")); assertEquals(1L,full.get("failure_seq"));
    }

    @Test void checksEveryStoredBoundaryAgainstSignedRecords() throws Exception {
        var p=producer(); var one=append(p,1,"GENESIS"); var two=append(p,2,hash(one));
        String head="update stream_heads set sequence_no=?,head_hash=? where stream_pk=?";
        sql.update(head,1,hash(one),p.pk()); expect("BROKEN_CHAIN",p,FULL);
        sql.update(head,2,"a".repeat(64),p.pk()); expect("BROKEN_CHAIN",p,FULL);
        sql.update(head,3,hash(two),p.pk()); expect("MISSING_RECORD",p,FULL);
        sql.update(head,2,hash(two),p.pk());
        expect("VERIFIED",p,FULL);
        var replacement=SignedDocuments.readRecord(record(p,2,hash(one)));
        sql.update("update log_records set id=?,canonical_bytes=?,signature=?,record_hash=? where stream_pk=? and sequence_no=2",
                UUID.fromString(replacement.body().get("id").asText()),replacement.canonicalBytes(),
                Base64.getDecoder().decode(replacement.signature()),replacement.hash(),p.pk());
        expect("CHECKPOINT_MISMATCH",p,FULL);
    }

    @Test void mismatchedSignedIdentifiersAndNoncanonicalBytesFailVerification() throws Exception {
        var p=producer(); var one=append(p,1,"GENESIS"); var two=append(p,2,hash(one));
        var original=SignedDocuments.readRecord(two);
        var other=producer();
        String where=" where stream_pk=? and sequence_no=2";
        var id=UUID.fromString(original.body().get("id").asText());
        for (var wire:List.of(sign(other,2,hash(one),"k1",other.pair(),id),sign(p,3,hash(one),"k1",p.pair(),id),
                sign(p,2,hash(one),"k1",p.pair(),UUID.randomUUID()),sign(p,2,hash(one),"different",p.pair(),id),
                sign(p,2,"a".repeat(64),"k1",p.pair(),id))) {
            var signed=SignedDocuments.readRecord(wire);
            sql.update("update log_records set canonical_bytes=?,record_hash=?"+where,signed.canonicalBytes(),signed.hash(),p.pk());
            expect("PROJECTION_MISMATCH",p,FULL);
        }
        sql.update("update log_records set canonical_bytes=?,record_hash=?,source_time=CURRENT_TIMESTAMP"+where,
                original.canonicalBytes(),original.hash(),p.pk());
        expect("PROJECTION_MISMATCH",p,FULL);
        var padded=Arrays.copyOf(original.canonicalBytes(),original.canonicalBytes().length+1);
        padded[padded.length-1]=' ';
        sql.update("update log_records set canonical_bytes=?,record_hash=?"+where,padded,Sha256Hasher.hash(padded),p.pk());
        expect("HASH_MISMATCH",p,FULL);
    }

    @Test void checkpointReferencesMustMatchEveryProtectedField() throws Exception {
        var p=producer(); append(p,1,"GENESIS"); expect("VERIFIED",p,FULL);
        String scope=VerificationScope.key(p.scope());
        var saved=sql.queryForMap("select * from integrity_checkpoints where scope_key=?",scope);
        for (String column:List.of("object_key","object_version","digest","record_hash","registry_digest","registry_version","sequence_no")) {
            String update="update integrity_checkpoints set "+column+"=? where scope_key=?";
            Object changed=column.equals("sequence_no")||column.equals("registry_version")?2L:"a".repeat(64);
            sql.update(update,changed,scope);
            try { expect("INCONCLUSIVE",p,FULL); } finally { sql.update(update,saved.get(column),scope); }
        }
        expect("VERIFIED",p,FULL);
    }

    @Test void retainedPlansReceiptsAndObjectBytesMustAgree() throws Exception {
        var p=producer(); append(p,1,"GENESIS"); expect("VERIFIED",p,FULL);
        Path dir=path("checkpoint.witness-dir").resolve(VerificationScope.key(p.scope()));
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        Path file=dir.resolve("1.plan"), receipt=dir.resolve("1.version");
        byte[] original=java.nio.file.Files.readAllBytes(file);
        for (String field:List.of("sequence","hash","registryVersion","registryDigest","digest","signed")) {
            var plan=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.readTree(original);
            switch(field) {
                case "sequence" -> plan.put(field,2);
                case "registryVersion" -> plan.put(field,0);
                case "signed" -> {
                    var wire=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.readTree(plan.get(field).binaryValue());
                    wire.put("signature",Base64.getEncoder().encodeToString(new byte[64]));
                    byte[] changed=mapper.writeValueAsBytes(wire);
                    plan.put(field,changed); plan.put("digest",Sha256Hasher.hash(changed));
                }
                default -> plan.put(field,"b".repeat(64));
            }
            java.nio.file.Files.write(file,mapper.writeValueAsBytes(plan));
            try { expect("INCONCLUSIVE",p,FULL); } finally { java.nio.file.Files.write(file,original); }
        }
        String version=java.nio.file.Files.readString(receipt);
        java.nio.file.Files.writeString(receipt,"unrecognized-version");
        try { expect("INCONCLUSIVE",p,FULL); } finally { java.nio.file.Files.writeString(receipt,version); }
        String key=objectKey(p);
        byte[] object=objects.data.put(key,new byte[]{0});
        try { expect("INCONCLUSIVE",p,FULL); } finally { objects.data.put(key,object); }
        java.nio.file.Files.delete(file);
        try { expect("INCONCLUSIVE",p,FULL); } finally { java.nio.file.Files.write(file,original); }
        java.nio.file.Files.delete(receipt);
        try { expect("INCONCLUSIVE",p,FULL); } finally { java.nio.file.Files.writeString(receipt,version); }
        objects.data.put(key+".extra",object);
        try { expect("INCONCLUSIVE",p,FULL); } finally { objects.data.remove(key+".extra"); }
        expect("VERIFIED",p,FULL);
    }

    @Test void finalizationRechecksTheSnapshotAndLaterFindings() throws Exception {
        var p=producer(); var wire=append(p,1,"GENESIS");
        var ticket=claim(queue.enqueue(p.scope(),FULL,null));
        var snapshot=scanner.scan(ticket);
        assertTrue(snapshot.verified());
        try {
            sql.update("update stream_heads set sequence_no=0,head_hash='GENESIS' where stream_pk=?",p.pk());
            assertThrows(java.io.IOException.class,()->finish.finish(ticket,snapshot));
            sql.update("update stream_heads set sequence_no=1,head_hash=? where stream_pk=?",hash(wire),p.pk());
            sql.update("update log_records set record_hash=? where stream_pk=?","a".repeat(64),p.pk());
            assertThrows(java.io.IOException.class,()->finish.finish(ticket,snapshot));
            sql.update("update log_records set record_hash=? where stream_pk=?",hash(wire),p.pk());
            var rotated=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            registration.rotate("admin","local",p.app(),p.scope().streamId(),"next",
                    Base64.getEncoder().encodeToString(rotated.getPublic().getEncoded()),1,1);
            assertThrows(java.io.IOException.class,()->finish.finish(ticket,snapshot));
            var newer=scanner.scan(ticket);
            assertEquals(409,submit(p,record(p,1,"GENESIS")).code());
            assertThrows(java.io.IOException.class,()->finish.finish(ticket,newer));
            assertEquals(0,sql.queryForObject("select count(*) from verification_results where job_id=?",Integer.class,ticket.id()));
        } finally { sql.update("update verification_jobs set state='CANCELLED' where id=?",ticket.id()); }
    }

    @Test void verificationRequiresKnownInstallationAndIndependentIdentities() throws Exception {
        var p=producer(); append(p,1,"GENESIS");
        Path installation=path("checkpoint.witness-dir").resolve("installation");
        String original=java.nio.file.Files.readString(installation);
        java.nio.file.Files.writeString(installation,UUID.randomUUID().toString());
        try { expect("INCONCLUSIVE",p,FULL); } finally { java.nio.file.Files.writeString(installation,original); }
        Path pin=path("checkpoint.root-file");
        String signer=java.nio.file.Files.readString(pin);
        java.nio.file.Files.copy(path("registry.root-file"),pin,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        try { expect("INCONCLUSIVE",p,FULL); } finally { java.nio.file.Files.writeString(pin,signer); }
        String digest=sql.queryForObject("select pin from verification_installation where singleton",String.class);
        sql.update("update verification_installation set pin=? where singleton","0".repeat(64));
        try { expect("INCONCLUSIVE",p,FULL); } finally { sql.update("update verification_installation set pin=? where singleton",digest); }
        assertThrows(IllegalStateException.class,()->new CheckpointArchive(objects,sql,new com.fasterxml.jackson.databind.ObjectMapper(),
                path("checkpoint.identity-file"),pin,path("checkpoint.witness-dir"),pin));
        expect("VERIFIED",p,FULL);
    }

    @Test void mismatchedWitnessInventoryAndRegistryPreventPublication() throws Exception {
        var p=producer(); append(p,1,"GENESIS"); expect("VERIFIED",p,FULL);
        var dir=path("checkpoint.witness-dir").resolve(VerificationScope.key(p.scope()));
        var scopeFile=dir.resolve("scope.json"); var registryFile=dir.resolve("1.registry");
        byte[] scope=java.nio.file.Files.readAllBytes(scopeFile);
        java.nio.file.Files.write(scopeFile,new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(producer().scope()));
        try {
            assertThrows(java.io.IOException.class,()->archive.remember(p.scope()));
            assertThrows(java.io.IOException.class,archive::witnessedScopes);
            expect("INCONCLUSIVE",p,FULL);
        } finally { java.nio.file.Files.write(scopeFile,scope); }
        String original=java.nio.file.Files.readString(registryFile);
        java.nio.file.Files.writeString(registryFile,"0".repeat(64));
        try { expect("INCONCLUSIVE",p,FULL); } finally { java.nio.file.Files.writeString(registryFile,original); }
        expect("VERIFIED",p,FULL);
    }

    @Test void pendingCheckpointRequiresExactObjectReadbackBeforeRecovery() throws Exception {
        var p=producer(); var wire=append(p,1,"GENESIS");
        var ticket=claim(queue.enqueue(p.scope(),FULL,null));
        var snapshot=scanner.scan(ticket);
        var point=archive.stage(p.scope(),1,hash(wire),snapshot.registry);
        try {
            for (String failure : List.of("missing","misnamed","changed")) {
                objects.onList.set(()->{
                    byte[] bytes=objects.data.remove(point.key());
                    if (failure.equals("misnamed")) objects.data.put(point.key()+".other",bytes);
                    if (failure.equals("changed")) objects.data.put(point.key(),new byte[]{1});
                });
                assertThrows(java.io.IOException.class,()->archive.reconcile(p.scope(),point));
                objects.data.remove(point.key());
                objects.data.remove(point.key()+".other");
            }
            assertThrows(java.io.IOException.class,()->finish.finish(ticket,snapshot));
        } finally { sql.update("update verification_jobs set state='CANCELLED' where id=?",ticket.id()); }
        expect("VERIFIED",p,INCREMENTAL);
        assertEquals(1,objects.list(point.key()).size());
    }

    @Test void missingSourcesAndUnregisteredKeysHaveDistinctObservations() throws Exception {
        var p=producer();
        var scope=new io.ledgerlog.protocol.StreamScope("local",p.scope().applicationId(),"new-stream");
        var stream=registration.createStream("admin","local",p.app(),scope.streamId());
        UUID id=queue.enqueue(scope,FULL,null); worker.execute(claim(id));
        assertEquals("INCONCLUSIVE",sql.queryForObject("select outcome from verification_results where job_id=?",String.class,id));
        sql.update("delete from stream_heads where stream_pk=?",stream.id());
        id=queue.enqueue(scope,FULL,null); worker.execute(claim(id));
        assertEquals("INCONCLUSIVE",sql.queryForObject("select outcome from verification_results where job_id=?",String.class,id));
        sql.update("delete from stream_heads where stream_pk=?",p.pk());
        var result=run(p,FULL);
        assertEquals("MISSING_RECORD",result.get("outcome")); assertNull(result.get("failure_seq"));
    }

    @Test void expiredWorkerCannotFinalizeAndCheckpointUploadResumesIdempotently() throws Exception {
        var p=producer(); append(p,1,"GENESIS"); var id=queue.enqueue(p.scope(),FULL,null);
        var old=claim(id); var scan=scanner.scan(old);
        sql.update("update verification_jobs set lease_ms=0 where id=?",id);
        var next=claim(id); assertNotEquals(old.token(),next.token()); assertEquals(2,next.attempt());
        assertThrows(VerificationJobs.LostLease.class,()->finish.finish(old,scan));
        objects.crashAfterUpload.set(true);
        worker.execute(next);
        assertEquals("RETRYING",sql.queryForObject("select state from verification_jobs where id=?",String.class,id));
        String prefix="checkpoints/"+VerificationScope.path(p.scope())+"/";
        assertEquals(1,objects.list(prefix).size());
        sql.update("update verification_jobs set due_ms=0 where id=?",id);
        worker.execute(claim(id));
        assertEquals("VERIFIED",sql.queryForObject("select outcome from verification_results where job_id=?",String.class,id));
        assertEquals(objectKey(p),objects.list(prefix).getFirst().key());
        expect("VERIFIED",p,FULL); assertEquals(1,objects.list(prefix).size());
    }

    @Test void concurrentAppendDoesNotMoveTheCapturedSnapshotOrBlockIngestion() throws Exception {
        var p=producer(); var one=append(p,1,"GENESIS");
        var id=queue.enqueue(p.scope(),FULL,null); var ticket=claim(id);
        var captured=new CountDownLatch(1); var resume=new CountDownLatch(1);
        objects.onList.set(()->{
            captured.countDown();
            try { assertTrue(resume.await(10,TimeUnit.SECONDS)); } catch (InterruptedException e) { throw new AssertionError(e); }
        });
        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var future=pool.submit(()->scanner.scan(ticket));
            try { assertTrue(captured.await(5,TimeUnit.SECONDS)); append(p,2,hash(one)); } finally { resume.countDown(); }
            var scan=future.get(10,TimeUnit.SECONDS); assertTrue(scan.verified()); assertEquals(1,scan.boundary);
            finish.finish(ticket,scan);
        }
        assertEquals(2L,run(p,INCREMENTAL).get("boundary_seq"));
    }
}
