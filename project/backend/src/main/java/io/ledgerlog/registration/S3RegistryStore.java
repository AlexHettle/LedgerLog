package io.ledgerlog.registration;

import io.ledgerlog.protocol.StreamScope;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

@Component
@Profile({"api","worker"})
class S3RegistryStore implements RegistryStore {
    private final S3Client s3;
    private final String bucket;

    S3RegistryStore(S3Client s3, @Value("${storage.bucket}") String bucket) {
        this.s3 = s3;
        this.bucket = bucket;
    }

    static String path(StreamScope scope, long revision) {
        return prefix(scope) + revision + ".json";
    }

    private static String prefix(StreamScope scope) {
        return "registry/" + segment(scope.organizationId()) + "/" + segment(scope.applicationId())
                + "/" + segment(scope.streamId()) + "/";
    }

    private static String segment(String id) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(id.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public long latestVersion(StreamScope scope) {
        String prefix = prefix(scope);
        var seen = new HashSet<Long>();
        long highest = 0;
        try {
            for (var page : s3.listObjectVersionsPaginator(ListObjectVersionsRequest.builder().bucket(bucket).prefix(prefix).build())) {
                if (!page.deleteMarkers().isEmpty()) throw ambiguous();
                for (var object : page.versions()) {
                    String key = object.key();
                    if (!key.startsWith(prefix) || !key.endsWith(".json") || !Boolean.TRUE.equals(object.isLatest()))
                        throw ambiguous();
                    String suffix = key.substring(prefix.length(), key.length() - 5);
                    long number = Long.parseLong(suffix);
                    if (number < 1 || !Long.toString(number).equals(suffix) || !seen.add(number)) throw ambiguous();
                    highest = Math.max(highest, number);
                }
            }
        } catch (NumberFormatException | SdkException e) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Cannot discover registry history", e);
        }
        if (highest != seen.size()) throw ambiguous();
        return highest;
    }

    private static ResponseStatusException ambiguous() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE, "Registry history is ambiguous");
    }

    @Override
    public Optional<byte[]> read(StreamScope scope, long revision) {
        String path = path(scope, revision);
        try {
            var page = s3.listObjectVersions(ListObjectVersionsRequest.builder().bucket(bucket).prefix(path).maxKeys(2).build());
            if (Boolean.TRUE.equals(page.isTruncated()) || !page.deleteMarkers().isEmpty() || page.versions().size() > 1)
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Registry history is ambiguous");
            if (page.versions().isEmpty()) return Optional.empty();
            var version = page.versions().getFirst();
            if (!path.equals(version.key()) || !Boolean.TRUE.equals(version.isLatest()) || version.versionId() == null
                    || "null".equals(version.versionId()) || version.size() == null || version.size() > 1048576)
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Invalid registry object version");
            var request = GetObjectRequest.builder().bucket(bucket).key(path).versionId(version.versionId()).build();
            return Optional.of(s3.getObjectAsBytes(request).asByteArray());
        } catch (SdkException e) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Cannot read registry", e);
        }
    }

    @Override
    public void create(StreamScope scope, long revision, byte[] signed) {
        try {
            var request = PutObjectRequest.builder().bucket(bucket).key(path(scope, revision)).ifNoneMatch("*")
                    .contentType("application/json").build();
            s3.putObject(request, RequestBody.fromBytes(signed));
        } catch (S3Exception e) {
            if (e.statusCode() == 412) return; // A competing writer won. Caller verifies retained bytes.
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Registry publication failed", e);
        } catch (SdkException e) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Registry unavailable", e);
        }
    }
}
