package io.ledgerlog.sdk;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.*;

/** A successful receipt is small. An oversized response is never a valid acknowledgment. */
final class ReceiptBody implements HttpResponse.BodySubscriber<byte[]> {
    private static final int LIMIT = 16 * 1024;
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private Flow.Subscription subscription;

    @Override public CompletionStage<byte[]> getBody() { return result; }
    @Override public void onSubscribe(Flow.Subscription sub) {
        subscription = sub;
        sub.request(Long.MAX_VALUE);
    }
    @Override public void onNext(List<ByteBuffer> buffers) {
        for (var buffer : buffers) {
            if (buffer.remaining() > LIMIT-bytes.size()) {
                result.complete(new byte[0]);
                subscription.cancel();
                return;
            }
            byte[] chunk = new byte[buffer.remaining()];
            buffer.get(chunk);
            bytes.writeBytes(chunk);
        }
    }
    @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    @Override public void onError(Throwable error) { result.completeExceptionally(error); }
}
