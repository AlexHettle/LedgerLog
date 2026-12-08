package io.ledgerlog.registration;

import io.ledgerlog.crypto.Sha256Hasher;
import java.nio.file.*;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("migrate")
class CheckpointBootstrap implements ApplicationRunner {
    private final JdbcTemplate db;
    private final Path identity,pin,witness;
    CheckpointBootstrap(JdbcTemplate db,@Value("${checkpoint.identity-file}") Path identity,
                        @Value("${checkpoint.root-file}") Path pin,@Value("${checkpoint.witness-dir}") Path witness) {
        this.db=db; this.identity=identity; this.pin=pin; this.witness=witness;
    }
    @Transactional(rollbackFor=Exception.class)
    public void run(ApplicationArguments args) throws Exception {
        UUID installation=db.queryForObject("select installation_id from foundation where singleton for update",UUID.class);
        var pins=db.queryForList("select pin from verification_installation",String.class);
        Path marker=witness.resolve("installation");
        if (pins.isEmpty()) {
            RegistryIdentity.initialize(identity,pin);
            if (!Files.exists(marker)) Files.writeString(marker,installation.toString(),StandardOpenOption.CREATE_NEW);
        }
        var pair=RegistryIdentity.pinned(identity,pin);
        String digest=Sha256Hasher.hash(pair.getPublic().getEncoded());
        if (!Files.readString(marker).equals(installation.toString()) || (!pins.isEmpty() && !pins.getFirst().equals(digest)))
            throw new IllegalStateException("Checkpoint installation identity mismatch");
        if (pins.isEmpty()) db.update("insert into verification_installation values(true,?)",digest);
    }
}
