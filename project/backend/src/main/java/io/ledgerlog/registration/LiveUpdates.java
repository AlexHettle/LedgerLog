package io.ledgerlog.registration;

import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.slf4j.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.stereotype.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import static org.springframework.http.HttpStatus.*;

@RestController
@Profile("api")
class LiveUpdates {
    private record Subscriber(String org,Semaphore changed,SseEmitter emitter) {
        void hint() { synchronized(changed) { if(changed.availablePermits()==0) changed.release(); } }
    }
    private final Set<Subscriber> clients=ConcurrentHashMap.newKeySet();
    private final Semaphore capacity=new Semaphore(128);
    private final ConsoleData data;
    private final DataSource source;
    private final ExecutorService threads=Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean listening=new AtomicBoolean();
    private static final Logger log=LoggerFactory.getLogger(LiveUpdates.class);
    LiveUpdates(ConsoleData data,DataSource source) { this.data=data; this.source=source; }

    @GetMapping(value="/api/v1/logs/live",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter subscribe(Principal actor,@RequestParam String organization,HttpSession session) {
        data.role(actor,organization);
        if(!capacity.tryAcquire()) throw new ResponseStatusException(TOO_MANY_REQUESTS,"Live connection limit reached");
        var emitter=new SseEmitter(300000L);
        var client=new Subscriber(organization,new Semaphore(1),emitter);
        clients.add(client);
        Runnable close=()->unsubscribe(client);
        emitter.onCompletion(close); emitter.onTimeout(close); emitter.onError(e->close.run());
        startListener();
        threads.submit(()->{
            try {
                while(clients.contains(client)) {
                    boolean changed=client.changed().tryAcquire(10,TimeUnit.SECONDS);
                    if(!clients.contains(client)) break;
                    if(session.getAttribute("SPRING_SECURITY_CONTEXT")==null) break;
                    data.role(actor,organization);
                    emitter.send(changed?SseEmitter.event().name("refresh").data("refresh"):SseEmitter.event().comment("heartbeat"));
                }
            } catch (Exception disconnected) {
                if(disconnected instanceof InterruptedException) Thread.currentThread().interrupt();
            } finally {close.run();emitter.complete();}
        });
        return emitter;
    }

    private void unsubscribe(Subscriber client) {
        if(clients.remove(client)) {
            capacity.release();
            client.hint();
        }
    }

    private void startListener() {
        if(!listening.compareAndSet(false,true)) return;
        threads.submit(()->{
            try {
                while(!clients.isEmpty() && !threads.isShutdown()) {
                    try(var connection=source.getConnection();var stmt=connection.createStatement()) {
                        stmt.execute("LISTEN ledgerlog_console");
                        clients.forEach(Subscriber::hint);
                        var pg=connection.unwrap(PGConnection.class);
                        while(!clients.isEmpty() && !threads.isShutdown()) {
                            var events=pg.getNotifications(1000);
                            if(events!=null) {
                                var orgs=new HashSet<String>();
                                for(var e:events) orgs.add(e.getParameter());
                                clients.stream().filter(c->orgs.contains(c.org())).forEach(Subscriber::hint);
                            }
                        }
                        stmt.execute("UNLISTEN ledgerlog_console");
                    } catch (Exception unavailable) {
                        if(!threads.isShutdown()) {
                            log.warn("Live notification connection interrupted",unavailable);
                            for(var c:clients) {
                                unsubscribe(c);
                                c.emitter().complete();
                            }
                            break;
                        }
                    }
                }
            } finally {
                listening.set(false);
                if(!clients.isEmpty() && !threads.isShutdown()) startListener();
            }
        });
    }
    @PreDestroy void close() {
        for(var client:clients) client.emitter().complete();
        threads.shutdownNow();
    }
}
