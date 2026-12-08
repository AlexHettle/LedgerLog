package io.ledgerlog.registration;

import io.ledgerlog.protocol.StreamScope;
import java.util.Optional;

/** Immutable numbered manifests, discoverable independently of application database pointers. */
interface RegistryStore {
    long latestVersion(StreamScope scope);
    Optional<byte[]> read(StreamScope scope, long version);
    void create(StreamScope scope, long version, byte[] signed);
}
