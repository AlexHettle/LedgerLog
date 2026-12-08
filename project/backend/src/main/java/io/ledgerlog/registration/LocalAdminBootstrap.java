package io.ledgerlog.registration;

import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("migrate")
class LocalAdminBootstrap implements ApplicationRunner {
    private final JdbcTemplate db;
    private final PasswordEncoder encoder;
    private final Path identity;
    private final Path pin;
    private final String password;

    LocalAdminBootstrap(JdbcTemplate db, PasswordEncoder encoder,
                        @Value("${registry.identity-file}") Path identity,
                        @Value("${registry.root-file}") Path pin,
                        @Value("${bootstrap.password}") String password) {
        this.db = db;
        this.encoder = encoder;
        this.identity = identity;
        this.pin = pin;
        this.password = password;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void run(ApplicationArguments arguments) throws Exception {
        db.queryForObject("select installation_id from foundation where singleton for update", java.util.UUID.class);
        if (db.queryForObject("select count(*) from organizations", Long.class) > 0) {
            RegistryIdentity.pinned(identity, pin);
            return;
        }
        if (password.length() < 16 || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72)
            throw new IllegalStateException("Bootstrap password must have at least 16 characters and fit 72 UTF-8 bytes");
        RegistryIdentity.initialize(identity, pin);
        db.update("insert into organizations(id) values (?)", "local");
        db.update("insert into ledger_users(username,password_hash) values (?,?)", "admin", encoder.encode(password));
        db.update("insert into organization_members(organization_id,username,member_role) values (?,?,?)",
                "local", "admin", "ADMIN");
    }
}
