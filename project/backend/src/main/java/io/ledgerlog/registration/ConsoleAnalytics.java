package io.ledgerlog.registration;

import java.security.Principal;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@Profile("api")
@RequestMapping("/api/v1")
class ConsoleAnalytics {
    private final ConsoleData data;
    private final ScanSchedules schedules;
    ConsoleAnalytics(ConsoleData data,ScanSchedules schedules) { this.data=data; this.schedules=schedules; }

    @GetMapping("/analytics/overview")
    Map<String,Object> overview(Principal p,@RequestHeader("X-Organization-Id") String org) {
        data.role(p,org);
        var counts=data.one("""
                select (select count(*) from log_records where organization_id=?) as records,
                (select count(*) from applications where organization_id=? and enabled) as active_applications,
                (select count(*) from log_streams s join applications a on a.id=s.application_pk where a.organization_id=?) as streams,
                (select count(*) from integrity_violations v join verification_streams s on s.scope_key=v.scope_key
                where s.organization_id=? and v.cleared_ms is null) as unresolved,
                (select count(*) from integrity_violations v join verification_streams s on s.scope_key=v.scope_key
                where s.organization_id=? and v.status<>'CLOSED') as open_violations
                """,org,org,org,org,org);
        var last=data.rows("""
                select s.application_id,s.stream_id,j.kind,v.outcome,v.end_ms,v.from_seq,v.boundary_seq,v.checked_count
                from verification_results v join verification_jobs j on j.id=v.job_id join verification_streams s on s.scope_key=j.scope_key
                where s.organization_id=? order by v.end_ms desc,j.id limit 1
                """,org);
        counts.put("lastScan",last.isEmpty()?null:last.getFirst()); return counts;
    }

    @GetMapping("/analytics/ingestion")
    Map<String,Object> ingestion(Principal p,@RequestHeader("X-Organization-Id") String org) {
        data.role(p,org);
        return Map.of("hours",data.rows("""
                with buckets as (select generate_series(date_trunc('hour',now())-interval '23 hours',
                date_trunc('hour',now()),interval '1 hour') as hour), counts as (
                select date_trunc('hour',ingested_at) as hour,count(*) as records from log_records
                where organization_id=? and ingested_at>=date_trunc('hour',now())-interval '23 hours' group by 1)
                select b.hour,coalesce(c.records,0) as records from buckets b left join counts c using(hour) order by b.hour
                """,org),"severity",data.rows("""
                select level,count(*) as records from log_records where organization_id=? and
                ingested_at>=date_trunc('hour',now())-interval '23 hours' group by level
                """,org));
    }
    @GetMapping("/analytics/integrity")
    List<Map<String,Object>> integrity(Principal p,@RequestHeader("X-Organization-Id") String org) {
        data.role(p,org);
        return data.rows("""
                select category,status,count(*) as findings,count(cleared_ms) as cleared from integrity_violations v
                join verification_streams s on s.scope_key=v.scope_key where s.organization_id=? group by category,status
                order by category,status
                """,org);
    }
    @GetMapping("/analytics/storage")
    Map<String,Object> storage(Principal p,@RequestHeader("X-Organization-Id") String org) {
        data.role(p,org);
        return data.one("select coalesce(sum(octet_length(canonical_bytes)+octet_length(signature)),0) as evidence_bytes from log_records where organization_id=?",org);
    }
    @GetMapping("/catalog/streams")
    List<Map<String,Object>> streams(Principal p,@RequestHeader("X-Organization-Id") String org,
            @RequestParam(defaultValue="") String q,@RequestParam(defaultValue="0") int offset) {
        data.role(p,org);
        if(q.length()>128 || offset<0 || offset>1000000) throw new ResponseStatusException(BAD_REQUEST);
        return data.rows("""
                select s.id,a.application_id,s.stream_id,h.sequence_no from log_streams s join applications a on a.id=s.application_pk
                join stream_heads h on h.stream_pk=s.id where a.organization_id=? and
                (position(lower(?) in lower(a.application_id))>0 or position(lower(?) in lower(s.stream_id))>0 or ?='')
                order by a.application_id,s.stream_id limit 100 offset ?
                """,org,q,q,q,offset);
    }
    @GetMapping("/verification/settings")
    ScanSchedules.Schedule settings(Principal p,@RequestHeader("X-Organization-Id") String org) {
        data.role(p,org); return schedules.get(org);
    }
    @PutMapping("/verification/settings")
    ScanSchedules.Schedule update(Principal p,@RequestHeader("X-Organization-Id") String org,@RequestBody ScanSchedules.Schedule s) {
        if(!data.role(p,org).equals("ADMIN")) throw new ResponseStatusException(FORBIDDEN);
        if(s.incrementalMs()<60000 || s.incrementalMs()>86400000 || s.fullMs()<s.incrementalMs() || s.fullMs()>604800000)
            throw new ResponseStatusException(BAD_REQUEST,"Incremental interval must be 1 minute to 1 day. Full interval must be at least that interval and at most 7 days.");
        data.db.update("""
                insert into scan_schedules values(?,?,?) on conflict(organization_id) do update set
                incremental_ms=excluded.incremental_ms,full_ms=excluded.full_ms
                """,org,s.incrementalMs(),s.fullMs());
        return s;
    }
}
