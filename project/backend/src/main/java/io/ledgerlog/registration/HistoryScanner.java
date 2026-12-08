package io.ledgerlog.registration;

import io.ledgerlog.crypto.*;
import io.ledgerlog.protocol.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
@Profile({"worker","verification-test"})
class HistoryScanner {
    static final class Scan {
        final long started;
        long from=1,boundary,checked,revoked;
        String headHash,checkpointDigest,category="VERIFIED",evidence="All checks passed for the reported range";
        Long failure;
        UUID recordId;
        RegistryDocuments.Revision registry;
        NavigableMap<Long,CheckpointArchive.Point> points=new TreeMap<>();
        Scan(long started) { this.started=started; }
        Scan fail(String code,Long sequence,UUID id,String reason) {
            category=code; failure=sequence; recordId=id; evidence=reason;
            return this;
        }
        boolean verified() { return category.equals("VERIFIED"); }
    }

    private record Row(UUID id,String org,UUID app,long seq,byte[] bytes,byte[] signature,String hash,
                       String previous,String key,Instant time,String level,String event,String payload) {
        static Row read(ResultSet r,int index) throws SQLException {
            return new Row(r.getObject("id",UUID.class),r.getString("organization_id"),r.getObject("application_pk",UUID.class),
                    r.getLong("sequence_no"),r.getBytes("canonical_bytes"),r.getBytes("signature"),r.getString("record_hash"),
                    r.getString("previous_hash"),r.getString("key_id"),r.getObject("source_time",OffsetDateTime.class).toInstant(),
                    r.getString("level"),r.getString("event"),r.getString("payload"));
        }
    }

    private final VerificationJobs jobs;
    private final JdbcTemplate db;
    private final StreamKeyLedger ledger;
    private final CheckpointArchive archive;
    private final int pageSize;
    HistoryScanner(VerificationJobs jobs,JdbcTemplate db,StreamKeyLedger ledger,CheckpointArchive archive,
                   @Value("${verification.batch-size:128}") int pageSize) {
        if (pageSize<1 || pageSize>1000) throw new IllegalArgumentException("Verification batch size must be 1 to 1000");
        this.jobs=jobs; this.db=db; this.ledger=ledger; this.archive=archive; this.pageSize=pageSize;
    }

    record Source(StreamKeyLedger.Stream stream,UUID app) {}
    Optional<Source> source(StreamScope scope) {
        return db.query("""
                select s.id,a.id,h.sequence_no,h.head_hash from log_streams s join applications a on a.id=s.application_pk
                join stream_heads h on h.stream_pk=s.id where a.organization_id=? and a.application_id=? and s.stream_id=?
                """,(r,n)->new Source(new StreamKeyLedger.Stream(r.getObject(1,UUID.class),scope,r.getLong(3),r.getString(4)),
                r.getObject(2,UUID.class)),scope.organizationId(),scope.applicationId(),scope.streamId()).stream().findFirst();
    }

    @Transactional(isolation=Isolation.REPEATABLE_READ,readOnly=true,timeoutString="${verification.snapshot-seconds:300}")
    public Scan scan(VerificationJobs.Ticket ticket) {
        Scan scan=new Scan(jobs.now());
        var source=source(ticket.scope());
        if (source.isEmpty()) return missingSource(scan,ticket.scope());
        var stream=source.get().stream();
        scan.boundary=stream.head(); scan.headHash=stream.headHash();
        try {
            var history=ledger.history(stream,false);
            history.requireActivated();
            if (history.committed()==0) return scan.fail("INCONCLUSIVE",null,null,"No activated producer registry");
            scan.registry=history.last();
            scan.points=archive.discover(stream.scope(),history);
        } catch (java.io.IOException | RuntimeException e) {
            return scan.fail("INCONCLUSIVE",null,null,"Protected checkpoint or registry history could not be authenticated");
        }
        if (!scan.points.isEmpty()) {
            var latest=scan.points.lastEntry().getValue().plan();
            scan.checkpointDigest=latest.digest();
            if (latest.sequence()>scan.boundary) return scan.fail("CHECKPOINT_MISMATCH",latest.sequence(),null,"Protected boundary exceeds the captured stream head");
        }
        Long max=db.queryForObject("select max(sequence_no) from log_records where stream_pk=?",Long.class,stream.pk());
        if (max!=null && max>scan.boundary) return scan.fail("BROKEN_CHAIN",max,null,"Stored sequence exceeds the captured stream head");
        String previous="GENESIS";
        if (ticket.kind()==VerificationJobs.Kind.INCREMENTAL) {
            for (var point:scan.points.descendingMap().values()) if (point.witnessed()) {
                scan.from=point.plan().sequence(); previous=null; break;
            }
        }
        long next=scan.from;
        while (next<=scan.boundary) {
            jobs.heartbeat(ticket,next-1);
            var page=db.query("""
                    select * from log_records where stream_pk=? and sequence_no>=? and sequence_no<=?
                    order by sequence_no limit ?
                    """,Row::read,stream.pk(),next,scan.boundary,pageSize);
            if (page.isEmpty()) return scan.fail("MISSING_RECORD",next,null,"Captured head requires a missing record");
            for (var row:page) {
                if (row.seq()!=next) return scan.fail("MISSING_RECORD",next,null,"Gap before the next stored sequence");
                scan.checked++;
                inspect(scan,source.get(),row,previous);
                if (!scan.verified()) return scan;
                var point=scan.points.get(next);
                if (point!=null && !point.plan().hash().equals(row.hash()))
                    return scan.fail("CHECKPOINT_MISMATCH",next,row.id(),"Record hash disagrees with protected checkpoint");
                previous=row.hash(); next++;
            }
        }
        if (!Objects.equals(previous,scan.headHash))
            return scan.fail("BROKEN_CHAIN",scan.boundary,null,"Reconstructed chain disagrees with the captured head hash");
        return scan;
    }

    private Scan missingSource(Scan scan,StreamScope scope) {
        try {
            var retained=ledger.retainedHistory(scope);
            if (retained.last().version()==0)
                return scan.fail("INCONCLUSIVE",null,null,"No retained registry to confirm the missing source");
            scan.registry=retained.last();
            var points=archive.discover(scope,retained);
            Long expected=null;
            if (!points.isEmpty()) {
                var plan=points.lastEntry().getValue().plan();
                scan.checkpointDigest=plan.digest(); expected=plan.sequence();
            }
            return scan.fail("MISSING_RECORD",expected,null,"Independently inventoried stream or its head is missing");
        } catch (java.io.IOException | RuntimeException unavailable) {
            return scan.fail("INCONCLUSIVE",null,null,"Missing source and unavailable protected history");
        }
    }

    private void inspect(Scan scan,Source source,Row r,String previous) {
        if (!Sha256Hasher.hash(r.bytes()).equals(r.hash())) {
            scan.fail("HASH_MISMATCH",r.seq(),r.id(),"SHA-256 of stored evidence differs from record hash");
            return;
        }
        try {
            var wire=CanonicalJsonSerializer.parseProtocolObject(r.bytes());
            wire.put("hash",r.hash()).put("signature",Base64.getEncoder().encodeToString(r.signature()));
            var signed=SignedDocuments.readRecord(CanonicalJsonSerializer.encode(wire));
            var b=signed.body();
            if (!Arrays.equals(r.bytes(),signed.canonicalBytes())) {
                scan.fail("HASH_MISMATCH",r.seq(),r.id(),"Stored evidence is not canonical"); return;
            }
            if (!source.stream().scope().equals(signed.scope()) || !source.app().equals(r.app()) ||
                    !r.org().equals(signed.scope().organizationId()) || signed.position()!=r.seq() ||
                    !UUID.fromString(b.path("id").textValue()).equals(r.id()) || !signed.keyId().equals(r.key()) ||
                    !r.previous().equals(b.path("previousHash").textValue()) || !r.time().equals(Instant.parse(b.path("timestamp").textValue())) ||
                    !r.level().equals(b.path("level").textValue()) || !r.event().equals(b.path("event").textValue()) ||
                    !payloadMatches((com.fasterxml.jackson.databind.node.ObjectNode)b.get("payload"),r.payload())) {
                scan.fail("PROJECTION_MISMATCH",r.seq(),r.id(),"Indexed record fields disagree with the signed evidence"); return;
            }
            var key=StreamKeyLedger.resolve(scan.registry,signed.keyId(),r.seq(),true);
            var grant=scan.registry.keys().stream().filter(g->g.keyId().equals(signed.keyId())).findFirst();
            if (key.isEmpty()) {
                scan.fail(grant.isEmpty()?"UNKNOWN_KEY":"UNAUTHORIZED_KEY",r.seq(),r.id(),"No historical grant authorizes this sequence"); return;
            }
            if (!Ed25519.verify(r.bytes(),signed.signature(),key.get())) {
                scan.fail("INVALID_SIGNATURE",r.seq(),r.id(),"Producer signature failed verification"); return;
            }
            if (grant.orElseThrow().revoked()) scan.revoked++;
            if (previous!=null && !previous.equals(r.previous())) scan.fail("BROKEN_CHAIN",r.seq(),r.id(),"Signed predecessor differs from reconstructed chain");
        } catch (IllegalArgumentException e) {
            scan.fail("INVALID_EVIDENCE",r.seq(),r.id(),"Stored evidence violates the signed document schema");
        }
    }

    private boolean payloadMatches(com.fasterxml.jackson.databind.node.ObjectNode signed,String projection) {
        try {
            return Arrays.equals(CanonicalJsonSerializer.encode(signed),CanonicalJsonSerializer.encode(
                    CanonicalJsonSerializer.parseProtocolObject(projection.getBytes(StandardCharsets.UTF_8))));
        } catch (IllegalArgumentException invalidProjection) {
            return false;
        }
    }
}
