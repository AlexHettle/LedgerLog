package io.ledgerlog.registration;

import io.ledgerlog.protocol.StreamScope;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
@Profile({"api","worker"})
class VerificationJobs {
    enum Kind { FULL, INCREMENTAL }
    record Ticket(UUID id,StreamScope scope,Kind kind,UUID token,int attempt) {}
    static class LostLease extends RuntimeException {}
    private final JdbcTemplate db;
    private final long lease;
    private final int maxAttempts;
    private final String timeQuery;

    VerificationJobs(JdbcTemplate db,@Value("${verification.lease-seconds:60}") int leaseSeconds,
                     @Value("${verification.max-attempts:5}") int maxAttempts,@Value("${spring.datasource.url}") String url) {
        if (leaseSeconds<1 || maxAttempts<1) throw new IllegalArgumentException("Invalid lease or attempt limit");
        this.db=db; this.lease=leaseSeconds*1000L; this.maxAttempts=maxAttempts;
        timeQuery=url.startsWith("jdbc:h2:")?"select current_timestamp":"select clock_timestamp()";
    }

    long now() { return db.queryForObject(timeQuery,OffsetDateTime.class).toInstant().toEpochMilli(); }
    static StreamScope scope(ResultSet r) throws SQLException {
        return new StreamScope(r.getString("organization_id"),r.getString("application_id"),r.getString("stream_id"));
    }

    void lockScope(StreamScope scope) {
        String key=VerificationScope.key(scope);
        db.update("insert into verification_streams values(?,?,?,?) on conflict do nothing",key,scope.organizationId(),scope.applicationId(),scope.streamId());
        db.queryForObject("select scope_key from verification_streams where scope_key=? for update",String.class,key);
    }

    @Transactional
    public UUID enqueue(StreamScope scope,Kind kind,Long window) {
        lockScope(scope);
        String key=VerificationScope.key(scope);
        if (window!=null) {
            var existing=db.queryForList("""
                    select id from verification_jobs where scope_key=? and kind=? and window_no is not null
                    and (window_no=? or state in ('PENDING','RUNNING','RETRYING')) order by created_ms desc limit 1
                    """,UUID.class,key,kind.name(),window);
            if (!existing.isEmpty()) return existing.getFirst();
        }
        UUID id=UUID.randomUUID(); long now=now();
        db.update("insert into verification_jobs(id,scope_key,kind,window_no,state,created_ms,due_ms) values(?,?,?,?,'PENDING',?,?)",
                id,key,kind.name(),window,now,now);
        return id;
    }

    @Transactional
    public Optional<Ticket> claim(String owner) {
        long now=now();
        var ids=db.queryForList("""
                select id from verification_jobs where (state in ('PENDING','RETRYING') and due_ms<=?)
                or (state='RUNNING' and lease_ms<=?) order by due_ms,created_ms,id limit 1 for update skip locked
                """,UUID.class,now,now);
        if (ids.isEmpty()) return Optional.empty();
        UUID id=ids.getFirst(), token=UUID.randomUUID();
        var ticket=db.queryForObject("""
                select s.*,j.kind,j.attempts from verification_jobs j join verification_streams s on s.scope_key=j.scope_key where j.id=?
                """,(r,n)->new Ticket(id,scope(r),Kind.valueOf(r.getString("kind")),token,r.getInt("attempts")+1),id);
        if (ticket.attempt()>maxAttempts) {
            terminal(id,now,"Worker lease expired at the attempt limit");
            return Optional.empty();
        }
        db.update("update verification_jobs set state='RUNNING',owner_id=?,token=?,lease_ms=?,attempts=?,progress_seq=0 where id=?",
                owner,token,now+lease,ticket.attempt(),id);
        return Optional.of(ticket);
    }

    @Transactional(propagation=Propagation.REQUIRES_NEW)
    public void heartbeat(Ticket t,long progress) {
        long now=now();
        if (db.update("""
                update verification_jobs set lease_ms=?,progress_seq=? where id=? and token=? and state='RUNNING' and lease_ms>?
                """,now+lease,progress,t.id(),t.token(),now)!=1) throw new LostLease();
    }

    @Transactional
    public void renew(Ticket t) {
        long now=now();
        db.update("update verification_jobs set lease_ms=? where id=? and token=? and state='RUNNING' and lease_ms>?",
                now+lease,t.id(),t.token(),now);
    }

    void fence(Ticket t) {
        var valid=db.queryForList("select lease_ms from verification_jobs where id=? and token=? and state='RUNNING' for update",
                Long.class,t.id(),t.token());
        if (valid.isEmpty() || valid.getFirst()<=now()) throw new LostLease();
    }

    // Finalization owns the job row, so its renewals must use the same transaction.
    Runnable publicationLease(Ticket t) {
        return new Runnable() {
            long nextRenewal;
            public void run() {
                long tick=System.nanoTime();
                if (nextRenewal!=0 && tick-nextRenewal<0) return;
                fence(t);
                renew(t);
                nextRenewal=tick+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(1,lease/4));
            }
        };
    }

    @Transactional
    public void failed(Ticket t,String message) {
        fence(t);
        long now=now();
        if (t.attempt()>=maxAttempts) terminal(t.id(),now,message);
        else db.update("""
                update verification_jobs set state='RETRYING',due_ms=?,last_error=?,token=null,owner_id=null,lease_ms=null where id=?
                """,now+Math.min(300000L,1000L << Math.min(18,t.attempt()-1)),message,t.id());
    }

    @Transactional
    public void rejected(StreamScope stream,IngestionService.Entry entry) {
        lockScope(stream);
        var r=entry.record();
        observe(VerificationScope.key(stream),"CONFLICTING_RECORD",r.position(),entry.id(),
                "Rejected signed content at an occupied sequence. Submitted hash "+r.hash(),now());
    }

    void observe(String scope,String category,Long sequence,UUID id,String evidence,long now) {
        String fingerprint=io.ledgerlog.crypto.Sha256Hasher.hash((scope+"/"+category+"/"+sequence+"/"+id+"/"+evidence)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (db.update("""
                update integrity_violations set last_ms=?,observations=observations+1,
                status=case when cleared_ms is not null then 'OPEN' else status end,cleared_ms=null where fingerprint=?
                """,now,fingerprint)==0) {
            db.update("""
                    insert into integrity_violations(id,scope_key,fingerprint,category,severity,sequence_no,record_id,evidence,
                    first_ms,last_ms,observations,status) values(?,?,?,?,?,?,?,?,?,?,1,'OPEN')
                    """,UUID.randomUUID(),scope,fingerprint,category,category.equals("INCONCLUSIVE")?"WARNING":"CRITICAL",
                    sequence,id,evidence,now,now);
        }
    }

    private void terminal(UUID id,long now,String message) {
        var scope=db.queryForObject("""
                select s.* from verification_streams s join verification_jobs j on j.scope_key=s.scope_key where j.id=?
                """,(r,n)->scope(r),id);
        lockScope(scope);
        observe(VerificationScope.key(scope),"INCONCLUSIVE",null,null,message,now);
        db.update("update verification_jobs set state='FAILED',last_error=?,token=null,owner_id=null,lease_ms=null where id=?",message,id);
        db.update("""
                insert into verification_results(job_id,outcome,start_ms,end_ms,from_seq,boundary_seq,checked_count,revoked_count,evidence)
                values(?,'INCONCLUSIVE',?,?,0,0,0,0,?)
                """,id,now,now,message);
    }

    @Transactional
    public void release(String owner) {
        db.update("""
                update verification_jobs set state='RETRYING',due_ms=?,token=null,owner_id=null,lease_ms=null
                where owner_id=? and state='RUNNING'
                """,now(),owner);
    }
}
