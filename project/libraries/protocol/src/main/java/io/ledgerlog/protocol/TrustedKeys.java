package io.ledgerlog.protocol;

import java.security.PublicKey;
import java.util.Optional;

/** Resolve externally authorized keys by purpose, stream and sequence (or manifest version). */
@FunctionalInterface
public interface TrustedKeys {
    Optional<PublicKey> resolve(DocumentType purpose, StreamScope scope, String keyId, long position);
}
