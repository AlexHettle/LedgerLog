package io.ledgerlog.registration;

import io.ledgerlog.protocol.StreamScope;
import java.security.Principal;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@Profile("api")
@RequestMapping("/api/v1")
class VerificationController {
    record Request(UUID streamId,VerificationJobs.Kind kind) {}
    enum Status { OPEN, ACKNOWLEDGED, INVESTIGATING, CLOSED }
    record Investigation(Status status,String note) {}
    private static final String JOBS="""
            select j.id,s.organization_id,s.application_id,s.stream_id,j.kind,j.state,j.created_ms,j.due_ms,j.attempts,
            j.progress_seq,j.lease_ms,j.last_error from verification_jobs j join verification_streams s on j.scope_key=s.scope_key
            where s.organization_id=?
            """;
    private static final String VIOLATIONS="""
            select v.id,s.organization_id,s.application_id,s.stream_id,v.category,v.severity,v.sequence_no,v.record_id,v.evidence,
            v.first_ms,v.last_ms,v.observations,v.cleared_ms,v.status from integrity_violations v
            join verification_streams s on v.scope_key=s.scope_key where s.organization_id=?
            """;
    private final VerificationJobs jobs;
    private final JdbcTemplate db;
    VerificationController(VerificationJobs jobs,JdbcTemplate db) { this.jobs=jobs; this.db=db; }

    private void authorize(Principal actor,String org,boolean write) {
        var roles=db.queryForList("select member_role from organization_members where organization_id=? and username=?",
                String.class,org,actor.getName());
        if (roles.isEmpty() || (write && !Set.of("ADMIN","OPERATOR").contains(roles.getFirst())))
            throw new ResponseStatusException(FORBIDDEN,"Organization role does not permit this operation");
    }
    private StreamScope stream(String org,UUID id) {
        return db.query("""
                select a.organization_id,a.application_id,s.stream_id from log_streams s join applications a on a.id=s.application_pk
                where s.id=? and a.organization_id=?
                """,(r,n)->VerificationJobs.scope(r),id,org).stream().findFirst().orElseThrow(VerificationController::missing);
    }
    private static ResponseStatusException missing() { return new ResponseStatusException(NOT_FOUND,"Resource unavailable in this organization"); }
    private int bounded(int limit) {
        if (limit<1 || limit>500) throw new ResponseStatusException(BAD_REQUEST,"Limit must be between 1 and 500");
        return limit;
    }
    private List<Map<String,Object>> rows(String query,Object... args) {
        return db.query(query,(r,n)-> {
            Map<String,Object> map=new LinkedHashMap<>();
            var meta=r.getMetaData();
            for (int i=1;i<=meta.getColumnCount();i++) {
                String[] words=meta.getColumnLabel(i).toLowerCase(Locale.ROOT).split("_");
                StringBuilder name=new StringBuilder(words[0]);
                for (int w=1;w<words.length;w++) name.append(Character.toUpperCase(words[w].charAt(0))).append(words[w].substring(1));
                map.put(name.toString(),r.getObject(i));
            }
            return map;
        },args);
    }
    private Map<String,Object> one(String query,Object... args) {
        return rows(query,args).stream().findFirst().orElseThrow(VerificationController::missing);
    }

    @PostMapping("/verification/jobs") @ResponseStatus(ACCEPTED)
    Map<String,UUID> enqueue(Principal actor,@RequestHeader("X-Organization-Id") String org,@RequestBody Request body) {
        authorize(actor,org,true);
        if (body.streamId()==null || body.kind()==null) throw new ResponseStatusException(BAD_REQUEST,"Stream ID and scan kind are required");
        return Map.of("id",jobs.enqueue(stream(org,body.streamId()),body.kind(),null));
    }
    @GetMapping("/verification/jobs")
    List<Map<String,Object>> jobs(Principal actor,@RequestHeader("X-Organization-Id") String org,@RequestParam(defaultValue="100") int limit) {
        authorize(actor,org,false);
        return rows(JOBS+" order by j.created_ms desc,j.id limit ?",org,bounded(limit));
    }
    @GetMapping("/verification/jobs/{id}")
    Map<String,Object> job(Principal actor,@RequestHeader("X-Organization-Id") String org,@PathVariable UUID id) {
        authorize(actor,org,false);
        var job=one(JOBS+" and j.id=?",org,id);
        job.put("result",rows("select * from verification_results where job_id=?",id).stream().findFirst().orElse(null));
        return job;
    }
    @PostMapping("/verification/jobs/{id}/cancel") @ResponseStatus(NO_CONTENT)
    @Transactional
    void cancel(Principal actor,@RequestHeader("X-Organization-Id") String org,@PathVariable UUID id) {
        authorize(actor,org,true);
        one(JOBS+" and j.id=?",org,id);
        if (db.update("""
                update verification_jobs set state='CANCELLED',token=null,owner_id=null,lease_ms=null
                where id=? and state in ('PENDING','RETRYING','RUNNING')
                """,id)==0 && !"CANCELLED".equals(db.queryForObject("select state from verification_jobs where id=?",String.class,id)))
            throw new ResponseStatusException(CONFLICT,"Job already finished");
    }

    @GetMapping("/streams/{id}/integrity")
    Map<String,Object> integrity(Principal actor,@RequestHeader("X-Organization-Id") String org,@PathVariable UUID id) {
        authorize(actor,org,false);
        var scope=stream(org,id);
        var key=VerificationScope.key(scope);
        var last=rows("""
                select j.kind,r.* from verification_jobs j join verification_results r on r.job_id=j.id
                where j.scope_key=? order by r.end_ms desc,j.id limit 1
                """,key);
        var unresolved=rows("""
                select category,count(*) over() as total from integrity_violations where scope_key=? and cleared_ms is null
                order by last_ms desc,id limit 1
                """,key);
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("scope",scope);
        Object outcome=last.isEmpty()?"NOT_VERIFIED":last.getFirst().get("outcome");
        result.put("outcome",unresolved.isEmpty()?outcome:unresolved.getFirst().get("category"));
        result.put("unresolvedCount",unresolved.isEmpty()?0:unresolved.getFirst().get("total"));
        result.put("lastScan",last.isEmpty()?null:last.getFirst());
        return result;
    }
    @GetMapping("/violations")
    List<Map<String,Object>> violations(Principal actor,@RequestHeader("X-Organization-Id") String org,@RequestParam(defaultValue="100") int limit) {
        authorize(actor,org,false);
        return rows(VIOLATIONS+" order by v.last_ms desc,v.id limit ?",org,bounded(limit));
    }
    @GetMapping("/violations/{id}")
    Map<String,Object> violation(Principal actor,@RequestHeader("X-Organization-Id") String org,@PathVariable UUID id) {
        authorize(actor,org,false);
        var violation=one(VIOLATIONS+" and v.id=?",org,id);
        violation.put("history",rows("select changed_ms,username,status,note from violation_history where violation_id=? order by changed_ms,id",id));
        return violation;
    }
    @PatchMapping("/violations/{id}") @Transactional
    Map<String,Object> investigate(Principal actor,@RequestHeader("X-Organization-Id") String org,@PathVariable UUID id,
                                   @RequestBody Investigation change) {
        authorize(actor,org,true);
        if ((change.status()==null && (change.note()==null || change.note().isBlank())) ||
                (change.note()!=null && change.note().length()>2048)) throw new ResponseStatusException(BAD_REQUEST,"Provide status or a note of up to 2048 characters");
        one(VIOLATIONS+" and v.id=?",org,id);
        String current=db.queryForObject("select status from integrity_violations where id=? for update",String.class,id);
        String status=change.status()==null?current:change.status().name();
        db.update("update integrity_violations set status=? where id=?",status,id);
        db.update("insert into violation_history values(?,?,?,?,?,?)",UUID.randomUUID(),id,jobs.now(),actor.getName(),status,
                change.note()==null?"":change.note());
        return violation(actor,org,id);
    }
}
