package io.ledgerlog;

import java.net.URI;
import java.time.Duration;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.InstanceProfileCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;

@Configuration(proxyBeanMethods = false)
@Profile({"api", "worker"})
class FoundationHealth {
    @Bean
    S3Client objectStore(@Value("${storage.endpoint}") URI endpoint,
                         @Value("${storage.region}") String region,
                         @Value("${storage.access-key}") String user,
                         @Value("${storage.secret-key:}") String password,
                         @Value("${storage.auth-mode:static}") String authMode) {
        var client = S3Client.builder()
                .region(Region.of(region))
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(3)));
        return switch (authMode) {
            case "instance-role" -> client.credentialsProvider(InstanceProfileCredentialsProvider.create()).build();
            case "static" -> client.endpointOverride(endpoint).forcePathStyle(true)
                    .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(user, password))).build();
            default -> throw new IllegalArgumentException("Unknown storage authentication mode: " + authMode);
        };
    }

    @Bean
    HealthIndicator storage(S3Client client, @Value("${storage.bucket}") String bucket) {
        var request = HeadBucketRequest.builder().bucket(bucket).build();
        return () -> {
            try {
                client.headBucket(request);
                return Health.up().build();
            } catch (RuntimeException unavailable) {
                return Health.down().build();
            }
        };
    }

    @Bean
    HealthIndicator schema(JdbcTemplate jdbc) {
        return () -> {
            try {
                jdbc.queryForObject("select installation_id from foundation where singleton", UUID.class);
                return Health.up().build();
            } catch (org.springframework.dao.DataAccessException unavailable) {
                return Health.down().build();
            }
        };
    }
}
