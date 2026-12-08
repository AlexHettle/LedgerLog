package io.ledgerlog;

import java.util.UUID;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class FoundationHealthTest {
    private final FoundationHealth foundation = new FoundationHealth();

    @Test
    void instanceRoleUsesRegionalS3WithoutLocalCredentials() {
        var local = URI.create("http://minio:9000");
        try (var aws = foundation.objectStore(local, "us-east-1", "", "", "instance-role");
             var minio = foundation.objectStore(local, "us-east-1", "local", "test-secret", "static")) {
            assertEquals(java.util.Optional.empty(), aws.serviceClientConfiguration().endpointOverride());
            assertEquals(java.util.Optional.of(local), minio.serviceClientConfiguration().endpointOverride());
        }
    }

    @Test
    void storageChecksTheConfiguredBucketAndReportsLostAccess() {
        var client = mock(S3Client.class);
        var request = HeadBucketRequest.builder().bucket("test-bucket").build();
        var indicator = foundation.storage(client, "test-bucket");
        assertEquals(Status.UP, indicator.health().getStatus());
        verify(client).headBucket(request);
        when(client.headBucket(request)).thenThrow(S3Exception.builder().statusCode(403).build());
        assertEquals(Status.DOWN, indicator.health().getStatus());
    }

    @Test
    void schemaRequiresTheMigratedDatabase() {
        var db = mock(JdbcTemplate.class);
        when(db.queryForObject("select installation_id from foundation where singleton", UUID.class))
                .thenReturn(UUID.randomUUID()).thenThrow(new CannotGetJdbcConnectionException("unavailable"));
        var indicator = foundation.schema(db);
        assertEquals(Status.UP, indicator.health().getStatus());
        assertEquals(Status.DOWN, indicator.health().getStatus());
    }
}
