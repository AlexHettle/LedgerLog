package io.ledgerlog;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.core.env.Profiles;

@SpringBootApplication
public class LedgerLog {
    public static void main(String[] args) {
        var context = SpringApplication.run(LedgerLog.class, args);
        if (context.getEnvironment().acceptsProfiles(Profiles.of("migrate"))) {
            context.close();
        }
    }
}
