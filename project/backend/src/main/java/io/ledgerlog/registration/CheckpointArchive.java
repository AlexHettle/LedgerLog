package io.ledgerlog.registration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.ledgerlog.crypto.*;
import io.ledgerlog.protocol.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.KeyPair;
import java.time.Instant;
import java.time.format.DateTimeFormatterBuilder;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** The protected volume witnesses expected objects independently of S3 listing and SQL indexes. */
@Component
@Profile({"worker","verification-test"})
class CheckpointArchive {
    static final String KEY_ID="local-checkpoint-1";
    record Plan(long sequence,String hash,long registryVersion,String registryDigest,String digest,byte[] signed) {}
    record Point(Plan plan,String key,String version,boolean witnessed) {}
    private final CheckpointObjects objects;
    private final KeyPair signer;
    private final Path root,pinFile;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    CheckpointArchive(CheckpointObjects objects, JdbcTemplate db, ObjectMapper json,
                      @Value("${checkpoint.identity-file}") Path identity,@Value("${checkpoint.root-file}") Path pin,
                      @Value("${checkpoint.witness-dir}") Path root,@Value("${registry.root-file}") Path registryPin) throws Exception {
        this.objects=objects; this.db=db; this.json=json; this.root=root; this.pinFile=pin;
        signer=RegistryIdentity.pinned(identity,pin);
        if (signer.getPublic().equals(Ed25519.decodePublicKey(Files.readString(registryPin).strip())))
            throw new IllegalStateException("Checkpoint and registry identities must be distinct");
    }

    void checkInstallation() throws IOException {
        var expected=db.queryForObject("select installation_id from foundation where singleton",UUID.class);
        var pin=db.queryForObject("select pin from verification_installation where singleton",String.class);
        if (!Files.readString(root.resolve("installation")).equals(expected.toString()) ||
                !signer.getPublic().equals(Ed25519.decodePublicKey(Files.readString(pinFile).strip())) ||
                !Sha256Hasher.hash(signer.getPublic().getEncoded()).equals(pin)) throw new IOException("Checkpoint witness mismatch");
    }

    Set<StreamScope> witnessedScopes() throws IOException {
        checkInstallation();
        var scopes=new HashSet<StreamScope>();
        try (var dirs=Files.newDirectoryStream(root)) {
            for (Path dir:dirs) if (Files.isDirectory(dir)) {
                var scope=json.readValue(Files.readAllBytes(dir.resolve("scope.json")),StreamScope.class);
                if (!dir.equals(directory(scope))) throw new IOException("Invalid witness scope");
                scopes.add(scope);
            }
        }
        return scopes;
    }

    Set<StreamScope> storedScopes(String prefix) {
        var scopes=new HashSet<StreamScope>();
        for (var ref:objects.list(prefix)) scopes.add(VerificationScope.fromObject(ref.key()));
        return scopes;
    }

    private Path directory(StreamScope scope) { return root.resolve(VerificationScope.key(scope)); }
    private String key(StreamScope scope,Plan plan) {
        return "checkpoints/"+VerificationScope.path(scope)+"/"+plan.sequence()+"-"+plan.digest()+".json";
    }

    // The filesystem and S3 operations run under the stream's separate verification lock.
    private void writeOnce(Path target,byte[] bytes) throws IOException {
        if (!Files.exists(target)) {
            Path temp=Files.createTempFile(target.getParent(),".pending-",".tmp");
            try {
                try (var file=FileChannel.open(temp,StandardOpenOption.WRITE)) {
                    var data=ByteBuffer.wrap(bytes); while (data.hasRemaining()) file.write(data); file.force(true);
                }
                Files.createLink(target,temp);
            } catch (FileAlreadyExistsException raced) {
                // A retry must agree byte-for-byte.
            } finally { Files.deleteIfExists(temp); }
        }
        if (!Arrays.equals(bytes,Files.readAllBytes(target))) throw new IOException("Conflicting protected witness");
    }

    void remember(StreamScope scope) throws IOException {
        checkInstallation();
        Files.createDirectories(directory(scope));
        writeOnce(directory(scope).resolve("scope.json"),json.writeValueAsBytes(scope));
    }

    void rememberRegistry(StreamScope scope,RegistryDocuments.Revision registry) throws IOException {
        remember(scope);
        writeOnce(directory(scope).resolve(registry.version()+".registry"),
                registry.digest().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    NavigableMap<Long,Point> discover(StreamScope scope,StreamKeyLedger.History history) throws IOException {
        return discover(scope,history,()->{});
    }

    NavigableMap<Long,Point> discover(StreamScope scope,StreamKeyLedger.History history,Runnable keepLease) throws IOException {
        checkInstallation();
        var refs=new HashMap<String,CheckpointObjects.Ref>();
        for (var ref:objects.list("checkpoints/"+VerificationScope.path(scope)+"/")) refs.put(ref.key(),ref);
        var points=new TreeMap<Long,Point>();
        var dir=directory(scope);
        if (Files.isDirectory(dir)) {
            if (!scope.equals(json.readValue(Files.readAllBytes(dir.resolve("scope.json")),StreamScope.class)))
                throw new IOException("Invalid witness scope");
            try (var files=Files.newDirectoryStream(dir,"*.registry")) {
                for (Path file:files) {
                    String name=file.getFileName().toString();
                    long version=Long.parseLong(name.substring(0,name.indexOf('.')));
                    if (!history.revision(version).digest().equals(Files.readString(file)))
                        throw new IOException("Registry disagrees with a previously observed version");
                }
            }
            try (var files=Files.newDirectoryStream(dir,"*.plan")) {
                for (Path file:files) {
                    Plan plan=json.readValue(Files.readAllBytes(file),Plan.class);
                    keepLease.run();
                    if (!file.getFileName().toString().equals(plan.sequence()+".plan")) throw new IOException("Invalid witness position");
                    validate(scope,plan,history);
                    String key=key(scope,plan);
                    var ref=refs.remove(key);
                    Path receipt=dir.resolve(plan.sequence()+".version");
                    boolean witnessed=Files.exists(receipt);
                    if (witnessed && (ref==null || !Files.readString(receipt).equals(ref.version())))
                        throw new IOException("Expected retained checkpoint version is unavailable");
                    if (ref!=null && !Arrays.equals(objects.read(ref),plan.signed()))
                        throw new IOException("Retained checkpoint disagrees with signed witness");
                    points.put(plan.sequence(),new Point(plan,key,ref==null?null:ref.version(),witnessed));
                }
            }
            try (var files=Files.newDirectoryStream(dir,"*.version")) {
                for (Path file:files) if (!points.containsKey(Long.parseLong(file.getFileName().toString().split("\\.")[0])))
                    throw new IOException("Missing checkpoint publication plan");
            }
        }
        if (!refs.isEmpty()) throw new IOException("Missing independent checkpoint witness");
        var sql=db.queryForList("select * from integrity_checkpoints where scope_key=?",VerificationScope.key(scope));
        for (var row:sql) {
            var point=points.get(((Number)row.get("sequence_no")).longValue());
            if (point==null || !point.witnessed() || !point.key().equals(row.get("object_key"))
                    || !point.version().equals(row.get("object_version")) || !point.plan().digest().equals(row.get("digest"))
                    || !point.plan().hash().equals(row.get("record_hash")) || !point.plan().registryDigest().equals(row.get("registry_digest"))
                    || point.plan().registryVersion()!=((Number)row.get("registry_version")).longValue())
                throw new IOException("Checkpoint SQL reference disagrees with protected history");
        }
        return points;
    }

    private void validate(StreamScope s,Plan plan,StreamKeyLedger.History history) throws IOException {
        if (plan.registryVersion()<1 || !history.revision(plan.registryVersion()).digest().equals(plan.registryDigest())
                || !plan.digest().equals(Sha256Hasher.hash(plan.signed()))) throw new IOException("Invalid checkpoint trust reference");
        var body=CanonicalJsonSerializer.parseProtocolObject(plan.signed());
        if (SignedDocuments.verify(DocumentType.STREAM_CHECKPOINT,plan.signed(),(type,scope,id,n)->
                scope.equals(s) && KEY_ID.equals(id) ? Optional.of(signer.getPublic()):Optional.empty())!=VerificationResult.VERIFIED
                || body.path("latestSequence").longValue()!=plan.sequence() || !plan.hash().equals(body.path("latestHash").textValue()))
            throw new IOException("Invalid checkpoint signature or boundary");
    }

    Point stage(StreamScope scope,long sequence,String hash,RegistryDocuments.Revision registry) throws IOException {
        remember(scope);
        var body=json.createObjectNode().put("schemaVersion",1).put("type","STREAM_CHECKPOINT")
                .put("organizationId",scope.organizationId()).put("applicationId",scope.applicationId()).put("streamId",scope.streamId())
                .put("latestSequence",sequence).put("latestHash",hash).put("keyId",KEY_ID)
                .put("timestamp",new DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(Instant.now()));
        byte[] wire=SignedDocuments.sign(DocumentType.STREAM_CHECKPOINT,json.writeValueAsBytes(body),(t,s,id)->signer.getPrivate());
        var plan=new Plan(sequence,hash,registry.version(),registry.digest(),Sha256Hasher.hash(wire),wire);
        writeOnce(directory(scope).resolve(sequence+".plan"),json.writeValueAsBytes(plan));
        return new Point(plan,key(scope,plan),null,false);
    }

    void reconcile(StreamScope scope,Point point) throws IOException {
        var p=point.plan();
        String version=point.version();
        if (!point.witnessed()) {
            if (version==null) objects.create(point.key(),p.signed());
            var refs=objects.list(point.key());
            if (refs.size()!=1 || !refs.getFirst().key().equals(point.key()) || !Arrays.equals(objects.read(refs.getFirst()),p.signed()))
                throw new IOException("Cannot verify checkpoint publication");
            version=refs.getFirst().version();
            writeOnce(directory(scope).resolve(p.sequence()+".version"),version.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        db.update("""
                insert into integrity_checkpoints(scope_key,sequence_no,record_hash,digest,object_key,object_version,registry_version,registry_digest)
                values(?,?,?,?,?,?,?,?) on conflict do nothing
                """,VerificationScope.key(scope),p.sequence(),p.hash(),p.digest(),point.key(),version,p.registryVersion(),p.registryDigest());
    }
}
