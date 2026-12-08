package io.ledgerlog.registration;

import com.fasterxml.jackson.databind.*;
import io.ledgerlog.crypto.Sha256Hasher;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.*;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@Profile("api")
@RequestMapping("/api/v1/logs")
@Transactional(readOnly=true,timeout=15)
class LogExplorer {
    private static final String SOURCE="""
             from log_records r join log_streams s on s.id=r.stream_pk join applications a on a.id=r.application_pk
             left join verification_streams vs on vs.organization_id=r.organization_id and vs.application_id=a.application_id and vs.stream_id=s.stream_id
            """;
    private static final String SCAN="""
             left join lateral (select v.* from verification_jobs j join verification_results v on v.job_id=j.id
               where j.scope_key=vs.scope_key order by v.end_ms desc,j.id limit 1) last on true
            """;
    private static final String STATUS="""
            case when last.failure_seq=r.sequence_no then last.outcome
                 when last.outcome='INCONCLUSIVE' and r.sequence_no between last.from_seq and last.boundary_seq then 'INCONCLUSIVE'
                 when last.outcome='VERIFIED' and r.sequence_no between last.from_seq and last.boundary_seq then 'VERIFIED'
                 else 'NOT_VERIFIED' end
            """;
    private static final String SUMMARY="""
            r.id,r.organization_id,a.application_id,s.stream_id,s.id as stream_pk,r.sequence_no,r.source_time,r.ingested_at,
            r.event,r.level,r.key_id,r.record_hash,r.previous_hash,last.end_ms as scan_ms,last.from_seq,last.boundary_seq,
            """+STATUS+" as integrity ";
    static final String SEARCH = "select "+SUMMARY+SOURCE+SCAN+" where r.organization_id=?";
    private static final String APPLICATION_FILTER = """
            r.application_pk=(select id from applications where organization_id=? and application_id=?)
            """;
    private static final Set<String> FILTERS=Set.of("application","stream","level","event","from","to","q","payload","integrity","limit","cursor");
    private static final Set<String> OBSERVATIONS=Set.of("NOT_VERIFIED","VERIFIED","INVALID_SIGNATURE","HASH_MISMATCH",
            "BROKEN_CHAIN","MISSING_RECORD","UNKNOWN_KEY","UNAUTHORIZED_KEY","PROJECTION_MISMATCH","INVALID_EVIDENCE",
            "CHECKPOINT_MISMATCH","INCONCLUSIVE");
    private final ConsoleData data;
    private final ObjectMapper json;
    LogExplorer(ConsoleData data,ObjectMapper json) { this.data=data; this.json=json; }

    record Page(List<Map<String,Object>> items,String nextCursor) {}
    record Cursor(String scope,String time,UUID id) {}
    private static ResponseStatusException bad(String message) { return new ResponseStatusException(BAD_REQUEST,message); }
    private static OffsetDateTime time(String value) {
        try { return OffsetDateTime.parse(value); } catch(RuntimeException invalid) { throw bad("Use an ISO timestamp with offset"); }
    }
    private JsonNode object(String value) {
        try {
            var node=json.readTree(value);
            if (node==null || !node.isObject()) throw bad("Payload must be a JSON object");
            return node;
        } catch(com.fasterxml.jackson.core.JsonProcessingException invalid) { throw bad("Invalid payload JSON"); }
    }
    private static void filter(StringBuilder sql,List<Object> args,String clause,Object value) {
        sql.append(" and ").append(clause); args.add(value);
    }

    @GetMapping
    Page search(Principal actor,@RequestHeader("X-Organization-Id") String org,@RequestParam Map<String,String> params) throws Exception {
        data.role(actor,org);
        if (!FILTERS.containsAll(params.keySet())) throw bad("Unknown search filter");
        int limit;
        try { limit=Integer.parseInt(params.getOrDefault("limit","100")); } catch(NumberFormatException invalid) { throw bad("Invalid limit"); }
        if(limit<1 || limit>500) throw bad("Limit must be 1 to 500");
        var query=new TreeMap<>(params);
        String cursor=query.remove("cursor"); query.remove("limit");
        String fingerprint=Sha256Hasher.hash(json.writeValueAsBytes(List.of(org,query)));
        var sql=new StringBuilder(SEARCH);
        var args=new ArrayList<Object>(); args.add(org);
        for(var e:query.entrySet()) {
            String v=e.getValue();
            int bound=e.getKey().equals("payload")?4096:256;
            if(v.isBlank() || v.length()>bound) throw bad("Invalid "+e.getKey()+" filter");
            switch(e.getKey()) {
                case "application" -> {
                    sql.append(" and ").append(APPLICATION_FILTER);
                    args.add(org);
                    args.add(v);
                }
                case "stream" -> filter(sql,args,"s.stream_id=?",v);
                case "event" -> filter(sql,args,"r.event=?",v);
                case "level" -> {
                    if(!Set.of("TRACE","DEBUG","INFO","WARN","ERROR","FATAL").contains(v)) throw bad("Unknown level");
                    filter(sql,args,"r.level=?",v);
                }
                case "from" -> filter(sql,args,"r.source_time>=?",time(v));
                case "to" -> filter(sql,args,"r.source_time<?",time(v));
                case "q" -> filter(sql,args,"to_tsvector('simple'::regconfig,r.event || ' ' || r.payload::text) @@ plainto_tsquery('simple',?)",v);
                case "payload" -> filter(sql,args,"r.payload @> cast(? as jsonb)",object(v).toString());
                case "integrity" -> {
                    if(!OBSERVATIONS.contains(v)) throw bad("Unknown integrity observation");
                    filter(sql,args,"("+STATUS+")=?",v);
                }
                default -> throw bad("Unknown filter");
            }
        }
        if(query.containsKey("from") && query.containsKey("to") && !time(query.get("from")).isBefore(time(query.get("to"))))
            throw bad("End must follow start");
        if(cursor!=null) {
            try {
                if(cursor.length()>512) throw new IllegalArgumentException();
                var c=json.readValue(Base64.getUrlDecoder().decode(cursor),Cursor.class);
                if(!fingerprint.equals(c.scope()) || c.id()==null) throw new IllegalArgumentException();
                sql.append(" and (r.source_time,r.id)<(?,?)"); args.add(time(c.time())); args.add(c.id());
            } catch(Exception invalid) { throw bad("Cursor does not match this search"); }
        }
        sql.append(" order by r.source_time desc,r.id desc limit ?"); args.add(limit+1);
        var rows=data.rows(sql.toString(),args.toArray());
        String next=null;
        if(rows.size()>limit) {
            rows=rows.subList(0,limit);
            var last=rows.getLast();
            next=Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsBytes(
                    new Cursor(fingerprint,last.get("sourceTime").toString(),(UUID)last.get("id"))));
        }
        return new Page(rows,next);
    }

    @GetMapping("/{id}")
    Map<String,Object> detail(Principal actor,@RequestHeader("X-Organization-Id") String org,@PathVariable UUID id) {
        data.role(actor,org);
        var row=data.one("select "+SUMMARY+",r.canonical_bytes,r.signature,cast(r.payload as varchar) as projected_payload"+
                SOURCE+SCAN+" where r.organization_id=? and r.id=?",org,id);
        byte[] canonical=(byte[])row.remove("canonicalBytes");
        row.put("canonicalBase64",Base64.getEncoder().encodeToString(canonical));
        row.put("signature",Base64.getEncoder().encodeToString((byte[])row.get("signature")));
        row.put("canonicalText",new String(canonical,StandardCharsets.UTF_8));
        long seq=((Number)row.get("sequenceNo")).longValue();
        row.put("neighbors",data.rows("""
                select id,sequence_no,record_hash,previous_hash,event from log_records where organization_id=? and stream_pk=?
                and sequence_no between ? and ? order by sequence_no
                """,org,row.get("streamPk"),Math.max(1,seq-2),seq+2));
        return row;
    }

    @GetMapping("/{id}/verification")
    Map<String,Object> evidence(Principal actor,@RequestHeader("X-Organization-Id") String org,@PathVariable UUID id) {
        data.role(actor,org);
        var record=data.one("select vs.scope_key,r.sequence_no "+SOURCE+" where r.organization_id=? and r.id=?",org,id);
        Object scope=record.get("scopeKey"),seq=record.get("sequenceNo");
        return Map.of("scans",data.rows("""
                select j.kind,v.* from verification_results v join verification_jobs j on v.job_id=j.id
                where j.scope_key=? and (? between v.from_seq and v.boundary_seq or v.failure_seq=?) order by v.end_ms desc,j.id limit 25
                """,scope,seq,seq),"checkpoints",data.rows("""
                select sequence_no,record_hash,digest,registry_version,registry_digest,object_key,object_version
                from integrity_checkpoints where scope_key=? and sequence_no>=? order by sequence_no limit 1
                """,scope,seq),"violations",data.rows("""
                select id,category,sequence_no,evidence,status,cleared_ms from integrity_violations where scope_key=? and
                (record_id=? or sequence_no=?) order by last_ms desc,id limit 25
                """,scope,id,seq));
    }
}
