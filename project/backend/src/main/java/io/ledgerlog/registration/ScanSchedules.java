package io.ledgerlog.registration;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Profile({"worker","api","verification-test"})
class ScanSchedules {
    record Schedule(long incrementalMs,long fullMs) {}
    final Schedule defaults;
    private final JdbcTemplate db;
    ScanSchedules(JdbcTemplate db,@Value("${verification.incremental-ms:300000}") long incremental,
                  @Value("${verification.full-ms:86400000}") long full) {
        if(incremental<1 || full<1) throw new IllegalArgumentException("Invalid scan interval");
        this.db=db; defaults=new Schedule(incremental,full);
    }
    Schedule get(String org) {
        return db.query("select incremental_ms,full_ms from scan_schedules where organization_id=?",
                (r,n)->new Schedule(r.getLong(1),r.getLong(2)),org).stream().findFirst().orElse(defaults);
    }
    Map<String,Schedule> overrides() {
        var schedules=new HashMap<String,Schedule>();
        db.query("select organization_id,incremental_ms,full_ms from scan_schedules",r->{
            schedules.put(r.getString(1),new Schedule(r.getLong(2),r.getLong(3)));
        });
        return schedules;
    }
}
