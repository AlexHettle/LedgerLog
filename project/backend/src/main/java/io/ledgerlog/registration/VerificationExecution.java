package io.ledgerlog.registration;

import io.ledgerlog.protocol.StreamScope;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import org.slf4j.*;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.*;

@Service
@Profile({"worker","verification-test"})
class VerificationExecution {
    private static final Logger log=LoggerFactory.getLogger(VerificationExecution.class);
    private final VerificationJobs jobs;
    private final CheckpointArchive archive;
    private final JdbcTemplate db;
    private final HistoryScanner scanner;
    private final VerificationFinalizer finalizer;
    private final ScanSchedules schedules;
    VerificationExecution(VerificationJobs jobs,JdbcTemplate db,CheckpointArchive archive,
                          HistoryScanner scanner,VerificationFinalizer finalizer,ScanSchedules schedules) {
        this.jobs=jobs; this.db=db; this.archive=archive; this.scanner=scanner; this.finalizer=finalizer;
        this.schedules=schedules;
    }
    void schedule() {
        Set<StreamScope> scopes=new LinkedHashSet<>(db.query("""
                select a.organization_id,a.application_id,s.stream_id from log_streams s join applications a on a.id=s.application_pk
                where exists(select 1 from producer_keys p where p.stream_pk=s.id)
                union select organization_id,application_id,stream_id from verification_streams
                """,(r,n)->VerificationJobs.scope(r)));
        try { scopes.addAll(archive.witnessedScopes()); }
        catch (Exception unavailable) { log.warn("Local stream inventory unavailable",unavailable); }
        for (String prefix:List.of("registry/","checkpoints/")) {
            try { scopes.addAll(archive.storedScopes(prefix)); }
            catch (RuntimeException unavailable) { log.warn("Cannot enumerate protected {} inventory",prefix,unavailable); }
        }
        long now=jobs.now();
        var overrides=schedules.overrides();
        for (var scope:scopes) {
            var schedule=overrides.getOrDefault(scope.organizationId(),schedules.defaults);
            jobs.enqueue(scope,VerificationJobs.Kind.INCREMENTAL,now/schedule.incrementalMs());
            jobs.enqueue(scope,VerificationJobs.Kind.FULL,now/schedule.fullMs());
        }
    }

    void execute(VerificationJobs.Ticket ticket) {
        try {
            var scan=scanner.scan(ticket);
            jobs.heartbeat(ticket,scan.from-1+scan.checked);
            finalizer.finish(ticket,scan);
        } catch (VerificationJobs.LostLease lost) {
            log.info("Verification job {} no longer owns its lease",ticket.id());
        } catch (Exception failure) {
            log.warn("Verification job {} interrupted during attempt {}",ticket.id(),ticket.attempt(),failure);
            try { jobs.failed(ticket,"Verification interrupted before finalization"); }
            catch (VerificationJobs.LostLease lost) { log.info("Job {} was already released",ticket.id()); }
        }
    }
}
