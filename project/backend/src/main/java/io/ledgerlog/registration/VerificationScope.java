package io.ledgerlog.registration;

import io.ledgerlog.crypto.Sha256Hasher;
import io.ledgerlog.protocol.StreamScope;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

final class VerificationScope {
    private static String encode(String id) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(id.getBytes(StandardCharsets.UTF_8));
    }
    static String path(StreamScope scope) {
        return encode(scope.organizationId())+"/"+encode(scope.applicationId())+"/"+encode(scope.streamId());
    }
    static String key(StreamScope scope) { return Sha256Hasher.hash(path(scope).getBytes(StandardCharsets.US_ASCII)); }
    static StreamScope fromObject(String key) {
        var parts=key.split("/",-1);
        if (parts.length!=5) throw new IllegalStateException("Malformed protected inventory");
        var scope=new StreamScope(decode(parts[1]),decode(parts[2]),decode(parts[3]));
        if (!key.startsWith(parts[0]+"/"+path(scope)+"/")) throw new IllegalStateException("Invalid scope encoding");
        return scope;
    }
    private static String decode(String s) { return new String(Base64.getUrlDecoder().decode(s),StandardCharsets.UTF_8); }
}
