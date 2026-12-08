package io.ledgerlog.registration;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

@Component
@Profile("worker")
class S3CheckpointObjects implements CheckpointObjects {
    private final S3Client client;
    private final String bucket;
    S3CheckpointObjects(S3Client client,@Value("${storage.bucket}") String bucket) { this.client=client; this.bucket=bucket; }

    public List<Ref> list(String prefix) {
        var refs=new TreeMap<String,Ref>();
        var request=ListObjectVersionsRequest.builder().bucket(bucket).prefix(prefix).build();
        for (var page:client.listObjectVersionsPaginator(request)) {
            if (!page.deleteMarkers().isEmpty()) throw new IllegalStateException("Protected history contains a delete marker");
            for (var obj:page.versions()) {
                if (!Boolean.TRUE.equals(obj.isLatest()) || obj.versionId()==null || obj.versionId().equals("null")
                        || obj.size()==null || obj.size()>1048576 || !obj.key().startsWith(prefix)
                        || refs.put(obj.key(),new Ref(obj.key(),obj.versionId()))!=null)
                    throw new IllegalStateException("Ambiguous protected object version");
            }
        }
        return List.copyOf(refs.values());
    }
    public byte[] read(Ref ref) {
        return client.getObjectAsBytes(r->r.bucket(bucket).key(ref.key()).versionId(ref.version())).asByteArray();
    }
    public void create(String key,byte[] bytes) {
        try {
            client.putObject(PutObjectRequest.builder().bucket(bucket).key(key).ifNoneMatch("*")
                    .contentType("application/json").build(),RequestBody.fromBytes(bytes));
        } catch (S3Exception e) { if (e.statusCode()!=412) throw e; }
    }
}
