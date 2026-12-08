package io.ledgerlog.protocol;

import io.ledgerlog.crypto.CanonicalJsonSerializer;
import java.util.Objects;

import static io.ledgerlog.protocol.WireFields.*;

public final class HashChainValidator {
    public record Head(StreamScope scope, long sequence, String hash) {
        public Head {
            Objects.requireNonNull(scope);
            require(sequence >= 0 && sequence <= CanonicalJsonSerializer.MAX_SAFE_INTEGER, "Invalid head sequence");
            require(sequence == 0 ? "GENESIS".equals(hash) : hash != null && HASH.matcher(hash).matches(),
                    "Invalid head hash");
        }

        public static Head genesis(StreamScope scope) { return new Head(scope, 0, "GENESIS"); }
    }

    public record Step(VerificationResult result, Head head) {}

    private HashChainValidator() {}

    /** Advance one signed link from a caller-supplied trusted boundary. Failures preserve the old head. */
    public static Step advance(Head head, byte[] wire, TrustedKeys trust) {
        SignedDocuments.Envelope record;
        try {
            record = SignedDocuments.parse(DocumentType.RECORD, wire, true);
        } catch (IllegalArgumentException e) {
            return new Step(VerificationResult.INVALID_SCHEMA, head);
        }
        if (!head.scope().equals(record.scope())) return new Step(VerificationResult.WRONG_STREAM, head);
        var authenticity = SignedDocuments.verifyEnvelope(DocumentType.RECORD, record, trust);
        if (authenticity != VerificationResult.VERIFIED) return new Step(authenticity, head);
        if (record.position() == head.sequence() && !head.hash().equals(record.hash())) {
            return new Step(VerificationResult.CONFLICTING_RECORD, head);
        }
        if (record.position() <= head.sequence()) return new Step(VerificationResult.OUT_OF_ORDER, head);
        if (record.position() != head.sequence() + 1) return new Step(VerificationResult.MISSING_RECORD, head);
        if (!head.hash().equals(text(record.body(), "previousHash"))) return new Step(VerificationResult.BROKEN_CHAIN, head);
        return new Step(VerificationResult.VERIFIED, new Head(head.scope(), record.position(), record.hash()));
    }
}
