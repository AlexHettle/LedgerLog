package io.ledgerlog.registration;

import java.io.IOException;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile({"worker","verification-test"})
class VerificationFinalizer {
    private final VerificationJobs jobs;
    private final JdbcTemplate db;
    private final StreamKeyLedger ledger;
    private final HistoryScanner scanner;
    private final CheckpointArchive archive;
    VerificationFinalizer(VerificationJobs jobs,JdbcTemplate db,StreamKeyLedger ledger,HistoryScanner scanner,CheckpointArchive archive) {
        this.jobs=jobs; this.db=db; this.ledger=ledger; this.scanner=scanner; this.archive=archive;
    }

    @Transactional(rollbackFor=Exception.class)
    public void finish(VerificationJobs.Ticket t,HistoryScanner.Scan scan) throws IOException {
        jobs.fence(t);
        jobs.lockScope(t.scope());
        String scope=VerificationScope.key(t.scope());
        boolean needsFull=false;
        if (scan.verified()) {
            var open=db.queryForList("select last_ms from integrity_violations where scope_key=? and cleared_ms is null",Long.class,scope);
            if (!open.isEmpty() && t.kind()!=VerificationJobs.Kind.FULL) {
                scan.fail("INCONCLUSIVE",null,null,"Outstanding integrity finding requires a full scan");
                needsFull=true;
            } else {
                if (open.stream().anyMatch(last->last>=scan.started)) throw new IOException("A newer finding requires a fresh snapshot");
                publish(t,scan);
                if (t.kind()==VerificationJobs.Kind.FULL)
                    db.update("update integrity_violations set cleared_ms=? where scope_key=? and cleared_ms is null",jobs.now(),scope);
            }
        }
        long now=jobs.now();
        if (!scan.verified() && !needsFull) jobs.observe(scope,scan.category,scan.failure,scan.recordId,scan.evidence,now);
        jobs.fence(t);
        db.update("""
                insert into verification_results(job_id,outcome,start_ms,end_ms,from_seq,boundary_seq,checked_count,revoked_count,
                failure_seq,record_id,evidence,registry_version,registry_digest,checkpoint_digest) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,t.id(),scan.category,scan.started,now,scan.from,scan.boundary,scan.checked,scan.revoked,scan.failure,
                scan.recordId,scan.evidence,scan.registry==null?null:scan.registry.version(),
                scan.registry==null?null:scan.registry.digest(),scan.checkpointDigest);
        db.update("""
                update verification_jobs set state='COMPLETED',progress_seq=?,lease_ms=null,owner_id=null,token=null,last_error=null where id=?
                """,scan.verified()?scan.boundary:scan.from-1+scan.checked,t.id());
    }

    private void publish(VerificationJobs.Ticket t,HistoryScanner.Scan scan) throws IOException {
        var source=scanner.source(t.scope()).orElseThrow(()->new IOException("Stream changed after snapshot"));
        var stream=source.stream();
        var keepLease=jobs.publicationLease(t);
        keepLease.run();
        var history=ledger.history(stream,false,keepLease);
        history.requireActivated();
        if (!history.last().digest().equals(scan.registry.digest()) || stream.head()<scan.boundary)
            throw new IOException("Stream registry or head changed during verification");
        if (scan.boundary>0 && !db.queryForList("select record_hash from log_records where stream_pk=? and sequence_no=?",
                String.class,stream.pk(),scan.boundary).equals(List.of(scan.headHash))) throw new IOException("Scanned boundary changed");
        var current=archive.discover(t.scope(),history,keepLease);
        if (!current.keySet().equals(scan.points.keySet())) throw new IOException("Checkpoint inventory changed during scan");
        archive.rememberRegistry(t.scope(),history.last());
        for (var entry:current.entrySet()) {
            keepLease.run();
            var p=entry.getValue();
            if (!p.plan().digest().equals(scan.points.get(entry.getKey()).plan().digest()))
                throw new IOException("Checkpoint changed during scan");
            // A pending intent can only be promoted after its actual record was scanned.
            if (!p.witnessed() && entry.getKey()<scan.from) throw new IOException("Pending boundary needs full scan");
            archive.reconcile(t.scope(),p);
        }
        if (scan.boundary>0 && !current.containsKey(scan.boundary)) {
            jobs.fence(t);
            var point=archive.stage(t.scope(),scan.boundary,scan.headHash,history.last());
            archive.reconcile(t.scope(),point);
            scan.checkpointDigest=point.plan().digest();
        }
    }

}
