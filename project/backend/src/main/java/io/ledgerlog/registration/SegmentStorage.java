package io.ledgerlog.registration;

import java.io.*;
import java.nio.file.*;
import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

@Component
@ConditionalOnProperty(name="archives.enabled", havingValue="true")
class SegmentStorage {
    private final S3Client s3;
    private final String bucket;
    final Path receipts;
    SegmentStorage(S3Client s3, @Value("${storage.bucket}") String bucket,
                   @Value("${archives.receipts:/run/archive-receipts}") Path receipts) {
        this.s3=s3; this.bucket=bucket; this.receipts=receipts;
    }

    String put(String key, byte[] bytes) throws IOException {
        try {
            s3.putObject(r -> r.bucket(bucket).key(key).ifNoneMatch("*").contentType("application/zip"), RequestBody.fromBytes(bytes));
        } catch (S3Exception ex) {
            if (ex.statusCode()!=412) throw ex;
        }
        var listed = s3.listObjectVersions(r -> r.bucket(bucket).prefix(key).maxKeys(2));
        if (listed.versions().size()!=1 || !listed.deleteMarkers().isEmpty() || Boolean.TRUE.equals(listed.isTruncated()))
            throw new IOException("Ambiguous archive object");
        var version=listed.versions().getFirst();
        if (!key.equals(version.key()) || !Boolean.TRUE.equals(version.isLatest()) || version.versionId()==null || "null".equals(version.versionId()))
            throw new IOException("Archive needs a retained object version");
        return version.versionId();
    }

    byte[] read(String key, String version, int limit) throws IOException {
        try (var stream=s3.getObject(r -> r.bucket(bucket).key(key).versionId(version))) {
            byte[] data=stream.readNBytes(limit+1);
            if (data.length>limit) throw new IOException("Oversized retained object");
            return data;
        }
    }

    void retain(Path file, byte[] evidence) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp=Files.createTempFile(file.getParent(), ".receipt-", ".tmp");
        try {
            Files.write(temp,evidence,StandardOpenOption.WRITE,StandardOpenOption.SYNC);
            try { Files.createLink(file,temp); }
            catch (FileAlreadyExistsException exists) {
                if (!Arrays.equals(Files.readAllBytes(file), evidence)) throw new IOException("Existing retention receipt disagrees");
            }
        } finally { Files.deleteIfExists(temp); }
    }
}
