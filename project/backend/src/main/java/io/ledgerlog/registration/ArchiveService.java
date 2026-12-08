package io.ledgerlog.registration;

import com.fasterxml.jackson.databind.node.*;
import io.ledgerlog.archive.ArchiveBundle;
import io.ledgerlog.crypto.*;
import io.ledgerlog.protocol.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import static org.springframework.http.HttpStatus.*;

@Service
@ConditionalOnProperty(name="archives.enabled", havingValue="true")
class ArchiveService {
    private final ConsoleData data;
    private final StreamKeyLedger ledger;
    private final RegistryStore registries;
    private final SegmentStorage storage;
    private final Path witness;
    private final ArchiveBundle.Keys keys;

    ArchiveService(ConsoleData data, StreamKeyLedger ledger, RegistryStore registries, SegmentStorage storage,
                   @Value("${checkpoint.witness-dir}") Path witness, @Value("${registry.root-file}") Path registryPin,
                   @Value("${checkpoint.root-file}") Path checkpointPin) throws IOException {
        this.data=data; this.ledger=ledger; this.registries=registries; this.storage=storage; this.witness=witness;
        this.keys = new ArchiveBundle.Keys(RegistryIdentity.KEY_ID, Ed25519.decodePublicKey(Files.readString(registryPin).strip()),
                CheckpointArchive.KEY_ID, Ed25519.decodePublicKey(Files.readString(checkpointPin).strip()));
    }

    record Request(UUID streamId, long firstSequence, long lastSequence, Long eligibleAfterMs) {}
    private StreamKeyLedger.Stream stream(String org, UUID pk) {
        var row=data.one("select a.application_id,s.stream_id from log_streams s join applications a on a.id=s.application_pk where s.id=? and a.organization_id=?",pk,org);
        return ledger.lock(pk,new StreamScope(org,(String)row.get("applicationId"),(String)row.get("streamId")));
    }
    private record Anchor(ObjectNode signed,long registryVersion,String registryDigest) {}
    private Anchor anchor(StreamScope scope,long seq) throws IOException {
        var dir=witness.resolve(VerificationScope.key(scope));
        var planFile=dir.resolve(seq+".plan");
        if (!Files.exists(planFile)) throw new ResponseStatusException(CONFLICT,"A completed checkpoint is required at sequence "+seq);
        var plan=CanonicalJsonSerializer.parseProtocolObject(Files.readAllBytes(planFile));
        String version=Files.readString(dir.resolve(seq+".version"));
        byte[] signed=Base64.getDecoder().decode(plan.required("signed").textValue());
        String digest=Sha256Hasher.hash(signed);
        String objectKey="checkpoints/"+VerificationScope.path(scope)+"/"+seq+"-"+digest+".json";
        if (seq!=plan.required("sequence").longValue() || !digest.equals(plan.required("digest").asText())
                || !Arrays.equals(signed,storage.read(objectKey,version,ArchiveBundle.CONTROL_BYTES)))
            throw new IOException("Checkpoint readback disagrees with independent witness");
        return new Anchor(CanonicalJsonSerializer.parseProtocolObject(signed),plan.required("registryVersion").longValue(),
                plan.required("registryDigest").textValue());
    }
    private Path receiptFile(StreamScope scope,long first) {
        return storage.receipts.resolve(VerificationScope.key(scope)).resolve(first+".json");
    }

    private static byte[] wire(ResultSet r) throws SQLException {
        byte[] evidence=r.getBytes("canonical_bytes");
        var body=CanonicalJsonSerializer.parseProtocolObject(evidence);
        if (!Arrays.equals(evidence,CanonicalJsonSerializer.encode(body))) throw new IllegalArgumentException("Noncanonical SQL evidence");
        body.put("hash",r.getString("record_hash")).put("signature",Base64.getEncoder().encodeToString(r.getBytes("signature")));
        if (body.required("sequence").longValue()!=r.getLong("sequence_no")
                || !body.required("previousHash").asText().equals(r.getString("previous_hash"))
                || !body.required("organizationId").asText().equals(r.getString("organization_id"))
                || !UUID.fromString(body.required("id").asText()).equals(r.getObject("id",UUID.class))
                || !body.required("event").asText().equals(r.getString("event"))
                || !body.required("level").asText().equals(r.getString("level"))
                || !body.required("keyId").asText().equals(r.getString("key_id"))
                || !Instant.parse(body.required("timestamp").asText()).equals(r.getTimestamp("source_time").toInstant())
                || !body.required("payload").equals(CanonicalJsonSerializer.parseProtocolObject(r.getString("payload").getBytes(StandardCharsets.UTF_8))))
            throw new IllegalArgumentException("Stored projection differs from signed event");
        return CanonicalJsonSerializer.encode(body);
    }
    private static final String RECORDS="select canonical_bytes,record_hash,signature,sequence_no,previous_hash,organization_id,id,event,level,key_id,source_time,payload from log_records where stream_pk=?";
    private byte[] records(UUID pk,long first,long last) {
        var bytes=new ByteArrayOutputStream();
        data.db.query(connection -> {
            var query=connection.prepareStatement(RECORDS+" and sequence_no between ? and ? order by sequence_no");
            query.setFetchSize(64); query.setObject(1,pk); query.setLong(2,first); query.setLong(3,last);
            return query;
        },(RowCallbackHandler)r -> {
            var row=wire(r);
            if (bytes.size()+row.length+1>ArchiveBundle.RECORD_BYTES) throw new ResponseStatusException(PAYLOAD_TOO_LARGE,"Segment exceeds uncompressed size limit");
            bytes.writeBytes(row); bytes.write('\n');
        });
        return bytes.toByteArray();
    }

    private static final String CATALOG="select g.* from archive_segments g join log_streams s on s.id=g.stream_pk join applications a on a.id=s.application_pk where a.organization_id=?";
    List<Map<String,Object>> list(String org) { return data.rows(CATALOG+" order by g.stream_pk,g.first_sequence",org); }
    Map<String,Object> get(String org,UUID id) { return data.one(CATALOG+" and g.id=?",org,id); }

    @Transactional(rollbackFor=Exception.class)
    public Map<String,Object> create(String org,Request request) throws IOException {
        if (request.streamId()==null || request.firstSequence()<1 || request.lastSequence()<request.firstSequence()
                || request.eligibleAfterMs()!=null && (request.eligibleAfterMs()<0 || request.eligibleAfterMs()>CanonicalJsonSerializer.MAX_SAFE_INTEGER))
            throw new ResponseStatusException(BAD_REQUEST,"Invalid archive range or retention date");
        var st=stream(org,request.streamId());
        long first=request.firstSequence(), last=request.lastSequence();
        var previous=data.rows(CATALOG+" and g.stream_pk=? order by g.first_sequence desc",org,st.pk());
        for (var row:previous) if (number(row,"firstSequence")==first) {
            if (number(row,"lastSequence")!=last || !Objects.equals(row.get("eligibleAfterMs"),request.eligibleAfterMs()))
                throw new ResponseStatusException(CONFLICT,"Range or retention conflicts with an existing segment");
            check(st,row);
            return row;
        }
        long next=previous.isEmpty()?1:number(previous.getFirst(),"lastSequence")+1;
        if (first!=next || last>st.head()) throw new ResponseStatusException(CONFLICT,"Expected contiguous range starting at "+next);
        if (!previous.isEmpty()) check(st,previous.getFirst());
        var end=anchor(st.scope(),last);
        var range=new ArchiveBundle.Range(st.scope(),first,last,end.registryVersion(),end.registryDigest());
        byte[] registry=registries.read(st.scope(),end.registryVersion()).orElseThrow(()->new IOException("Missing retained registry"));
        var start=first==1?NullNode.instance:anchor(st.scope(),first-1).signed();
        byte[] bundle=ArchiveBundle.pack(range,registry,records(st.pk(),first,last),start,end.signed());
        String hash=Sha256Hasher.hash(bundle);
        String key="archives/"+VerificationScope.path(st.scope())+"/"+first+"-"+last+".zip";
        var receipt=JsonNodeFactory.instance.objectNode().put("format","ledgerlog-receipt-v1").put("organizationId",org)
                .put("applicationId",st.scope().applicationId()).put("streamId",st.scope().streamId())
                .put("firstSequence",first).put("lastSequence",last).put("registryVersion",range.registryVersion())
                .put("registryDigest",range.registryDigest()).put("archiveSha256",hash).put("objectKey",key)
                .put("eligibleAfterMs",request.eligibleAfterMs());
        receipt.set("startCheckpoint",start);
        receipt.set("endCheckpoint",end.signed());
        var verified=ArchiveBundle.verify(bundle,keys,receipt);
        boundary(st,verified.head());
        String version=storage.put(key,bundle);
        ArchiveBundle.verify(storage.read(key,version,ArchiveBundle.ZIP_BYTES),keys,receipt);
        receipt.put("objectVersion",version);
        storage.retain(receiptFile(st.scope(),first),CanonicalJsonSerializer.encode(receipt));
        UUID id=UUID.randomUUID();
        data.db.update("insert into archive_segments (id,stream_pk,first_sequence,last_sequence,object_key,object_version,archive_digest,eligible_after_ms) values (?,?,?,?,?,?,?,?)",
                id,st.pk(),first,last,key,version,hash,request.eligibleAfterMs());
        return get(org,id);
    }

    private static long number(Map<String,Object> row,String name) {return ((Number)row.get(name)).longValue();}
    private void boundary(StreamKeyLedger.Stream st,HashChainValidator.Head end) throws IOException {
        if (st.head()<end.sequence()) throw new IOException("Hot head precedes archived checkpoint");
        if (st.head()==end.sequence()) {
            if (!st.headHash().equals(end.hash())) throw new IOException("Hot head hash mismatch");
            return;
        }
        var next=data.db.query(RECORDS+" and sequence_no=?",(r,n)->wire(r),st.pk(),end.sequence()+1);
        if (next.isEmpty()) {
            // A cold successor is credible only if its retained version and signed start anchor verify.
            var rows=data.rows(CATALOG+" and g.stream_pk=? and g.first_sequence=?",st.scope().organizationId(),st.pk(),end.sequence()+1);
            if (rows.isEmpty()) throw new IOException("Missing hot/cold successor");
            var cold=load(st,rows.getFirst());
            var range=cold.verified().range();
            if (!eligibility(cold).witnessed() || records(st.pk(),range.first(),range.last()).length!=0)
                throw new IOException("Missing hot successor without evidence of complete eligible retirement");
            if (!cold.receipt().required("startCheckpoint").required("latestHash").asText().equals(end.hash()))
                throw new IOException("Cold successor boundary mismatch");
            return;
        }
        var history=ledger.history(st);
        history.requireActivated();
        var step=HashChainValidator.advance(end,next.getFirst(),(t,s,k,n)->StreamKeyLedger.resolve(history.last(),k,n,true));
        if (step.result()!=VerificationResult.VERIFIED) throw new IOException("Hot successor boundary mismatch: "+step.result());
    }

    record Loaded(byte[] bytes,ObjectNode receipt,ArchiveBundle.Verified verified,boolean eligible) {}
    private Loaded load(StreamKeyLedger.Stream st,Map<String,Object> row) throws IOException {
        var receipt=CanonicalJsonSerializer.parseProtocolObject(Files.readAllBytes(receiptFile(st.scope(),number(row,"firstSequence"))));
        long last=number(row,"lastSequence");
        if (!Objects.equals(row.get("objectKey"),receipt.required("objectKey").asText())
                || !Objects.equals(row.get("objectVersion"),receipt.required("objectVersion").asText())
                || !Objects.equals(row.get("archiveDigest"),receipt.required("archiveSha256").asText())
                || !Objects.equals(row.get("eligibleAfterMs"),receipt.required("eligibleAfterMs").isNull()?null:receipt.get("eligibleAfterMs").longValue()))
            throw new IOException("Catalog differs from protected archive receipt");
        byte[] bytes=storage.read((String)row.get("objectKey"),(String)row.get("objectVersion"),ArchiveBundle.ZIP_BYTES);
        var verified=ArchiveBundle.verify(bytes,keys,receipt);
        if (!st.scope().equals(verified.range().scope()) || verified.range().first()!=number(row,"firstSequence") || verified.range().last()!=last)
            throw new IOException("Retained archive range mismatch");
        return new Loaded(bytes,receipt,verified,false);
    }
    private record Eligibility(boolean due,Path marker,byte[] decision) {
        boolean witnessed() throws IOException {
            return due && Files.exists(marker) && Arrays.equals(decision,Files.readAllBytes(marker));
        }
    }
    private Eligibility eligibility(Loaded loaded) {
        var range=loaded.verified().range();
        var after=loaded.receipt().required("eligibleAfterMs");
        boolean due=!after.isNull() && System.currentTimeMillis()>=after.longValue();
        Path marker=receiptFile(range.scope(),range.first()).resolveSibling(range.first()+".eligible.json");
        var evidence=JsonNodeFactory.instance.objectNode().put("decision","ELIGIBLE_FOR_HOT_REMOVAL")
                .put("receiptSha256",Sha256Hasher.hash(CanonicalJsonSerializer.encode(loaded.receipt())));
        evidence.set("effectiveAfterMs",after);
        return new Eligibility(due,marker,CanonicalJsonSerializer.encode(evidence));
    }
    private Loaded check(StreamKeyLedger.Stream st,Map<String,Object> row) throws IOException {
        var loaded=load(st,row);
        var range=loaded.verified().range();
        var hot=records(st.pk(),range.first(),range.last());
        var policy=eligibility(loaded);
        boolean retired=hot.length==0 && policy.witnessed();
        if (!retired && !loaded.verified().recordsSha256().equals(Sha256Hasher.hash(hot)))
            throw new IOException("Hot records differ from the verified cold segment");
        if (range.first()>1) {
            var prior=data.rows(CATALOG+" and g.stream_pk=? and g.last_sequence=?",st.scope().organizationId(),st.pk(),range.first()-1);
            if (prior.size()!=1 || !load(st,prior.getFirst()).verified().head().hash()
                    .equals(loaded.receipt().required("startCheckpoint").required("latestHash").asText()))
                throw new IOException("Cold predecessor boundary mismatch");
        }
        boundary(st,loaded.verified().head());
        if (policy.due()) storage.retain(policy.marker(),policy.decision());
        return new Loaded(loaded.bytes(),loaded.receipt(),loaded.verified(),policy.due());
    }
    @Transactional(rollbackFor=Exception.class)
    public Loaded checked(String org,UUID id) throws IOException {
        var row=get(org,id);
        return check(stream(org,(UUID)row.get("streamPk")),row);
    }
}
