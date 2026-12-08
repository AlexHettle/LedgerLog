package io.ledgerlog.registration;

import io.ledgerlog.protocol.StreamScope;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class S3RegistryStoreTest {
    private final S3Client client = mock(S3Client.class);
    private final S3RegistryStore store = new S3RegistryStore(client, "trust");
    private final StreamScope scope = new StreamScope("org", "app", "payments");
    private final String path = S3RegistryStore.path(scope, 1);
    private final ListObjectVersionsRequest listing = ListObjectVersionsRequest.builder()
            .bucket("trust").prefix(path).maxKeys(2).build();

    @Test
    void readsTheExplicitRetainedVersion() {
        byte[] bytes = {1, 2, 3};
        var version = ObjectVersion.builder().key(path).versionId("one").isLatest(true).size(3L).build();
        when(client.listObjectVersions(listing)).thenReturn(ListObjectVersionsResponse.builder().versions(version).build());
        var get = GetObjectRequest.builder().bucket("trust").key(path).versionId("one").build();
        when(client.getObjectAsBytes(get)).thenReturn(ResponseBytes.fromByteArray(GetObjectResponse.builder().build(), bytes));
        assertArrayEquals(bytes, store.read(scope, 1).orElseThrow());
        verify(client).getObjectAsBytes(get);
    }

    @Test
    void discoversContiguousRevisionsAcrossAllPagesAndRejectsAmbiguousHistory() {
        var inventory = ListObjectVersionsRequest.builder().bucket("trust")
                .prefix(path.substring(0, path.lastIndexOf('/') + 1)).build();
        var pages = new software.amazon.awssdk.services.s3.paginators.ListObjectVersionsIterable(client, inventory);
        when(client.listObjectVersionsPaginator(inventory)).thenReturn(pages);
        var first = ObjectVersion.builder().key(path).isLatest(true).versionId("one").build();
        var second = first.toBuilder().key(S3RegistryStore.path(scope, 2)).versionId("two").build();
        when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenReturn(ListObjectVersionsResponse.builder()
                .versions(first).isTruncated(true).nextKeyMarker(path).nextVersionIdMarker("one").build(),
                ListObjectVersionsResponse.builder().versions(second).build());
        assertEquals(2, store.latestVersion(scope));
        for (var invalid : List.of(
                ListObjectVersionsResponse.builder().versions(second).build(),
                ListObjectVersionsResponse.builder().versions(first, first).build(),
                ListObjectVersionsResponse.builder().versions(first.toBuilder().isLatest(false).build()).build(),
                ListObjectVersionsResponse.builder().deleteMarkers(DeleteMarkerEntry.builder().key(path).build()).build())) {
            when(client.listObjectVersions(any(ListObjectVersionsRequest.class))).thenReturn(invalid);
            assertEquals(503, assertThrows(ResponseStatusException.class, () -> store.latestVersion(scope)).getStatusCode().value());
        }
    }

    @Test
    void onlyAnEmptyVersionListingMeansUnregistered() {
        when(client.listObjectVersions(listing)).thenReturn(ListObjectVersionsResponse.builder().build());
        assertTrue(store.read(scope, 1).isEmpty());
        var version = ObjectVersion.builder().key(path).versionId("one").isLatest(true).size(5L).build();
        for (var bad : List.of(
                ListObjectVersionsResponse.builder().versions(version, version).build(),
                ListObjectVersionsResponse.builder().deleteMarkers(DeleteMarkerEntry.builder().key(path).build()).build(),
                ListObjectVersionsResponse.builder().isTruncated(true).build(),
                ListObjectVersionsResponse.builder().versions(version.toBuilder().versionId("null").build()).build())) {
            when(client.listObjectVersions(listing)).thenReturn(bad);
            assertEquals(503, assertThrows(ResponseStatusException.class, () -> store.read(scope, 1)).getStatusCode().value());
        }
    }

    @Test
    void usesConditionalCreationAndPropagatesStorageFailures() {
        var put = PutObjectRequest.builder().bucket("trust").key(path).ifNoneMatch("*").contentType("application/json").build();
        when(client.putObject(eq(put), any(RequestBody.class)))
                .thenThrow(S3Exception.builder().statusCode(412).build())
                .thenThrow(S3Exception.builder().statusCode(403).build());
        store.create(scope, 1, new byte[]{1});
        assertEquals(503, assertThrows(ResponseStatusException.class, () -> store.create(scope, 1, new byte[]{2})).getStatusCode().value());
        verify(client, times(2)).putObject(eq(put), any(RequestBody.class));
    }
}
