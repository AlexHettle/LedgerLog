package io.ledgerlog.registration;

import jakarta.annotation.PreDestroy;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;

@Component
@Profile("worker")
@EnableScheduling
class VerificationWorker {
    private final String owner=UUID.randomUUID().toString();
    private final VerificationExecution execution;
    private final VerificationJobs jobs;
    private volatile boolean stopping;
    private volatile VerificationJobs.Ticket active;
    VerificationWorker(VerificationExecution execution,VerificationJobs jobs) { this.execution=execution; this.jobs=jobs; }

    @Scheduled(fixedDelayString="${verification.scheduler-ms:15000}")
    void schedule() { if (!stopping) execution.schedule(); }

    @Scheduled(fixedDelayString="${verification.poll-ms:1000}")
    void work() {
        synchronized (this) {
            if (stopping) return;
            active=jobs.claim(owner).orElse(null);
        }
        if (active==null) return;
        try { execution.execute(active); } finally { active=null; }
    }

    @Scheduled(fixedDelayString="${verification.renew-ms:15000}")
    void renew() {
        var t=active;
        if (t!=null && !stopping) jobs.renew(t);
    }

    @PreDestroy synchronized void shutdown() {
        stopping=true;
        jobs.release(owner);
    }
}
