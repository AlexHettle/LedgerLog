package io.ledgerlog.registration;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("api")
class ProducerRateLimit {
    private record Window(long second, long requests) {}
    private final ConcurrentHashMap<UUID,Window> windows = new ConcurrentHashMap<>();
    private final AtomicLong cleanup = new AtomicLong(Long.MIN_VALUE);
    private final int limit;

    ProducerRateLimit(@Value("${ingestion.requests-per-second:2000}") int limit) {
        if (limit < 1) throw new IllegalArgumentException("Invalid producer request rate");
        this.limit = limit;
    }

    boolean allow(UUID credential) {
        long second = Math.floorDiv(System.nanoTime(),1_000_000_000L);
        long previous = cleanup.get();
        if (second != previous && cleanup.compareAndSet(previous,second))
            windows.entrySet().removeIf(e -> e.getValue().second() < second-1);
        var window = windows.compute(credential,(id,old) -> old == null || old.second() < second
                ? new Window(second,1) : new Window(old.second(),old.requests()+1));
        return window.requests() <= limit;
    }
}
