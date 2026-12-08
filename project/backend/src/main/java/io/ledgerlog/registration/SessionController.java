package io.ledgerlog.registration;

import java.security.Principal;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
@Profile("api")
class SessionController {
    private final JdbcTemplate db;
    SessionController(JdbcTemplate db) { this.db = db; }

    record Membership(String organizationId, String role) {}
    record Session(String username, List<Membership> memberships) {}
    record Csrf(String headerName, String token) {}

    @GetMapping("/csrf")
    Csrf csrf(CsrfToken token) { return new Csrf(token.getHeaderName(), token.getToken()); }

    @GetMapping("/me")
    Session me(Principal user) {
        return new Session(user.getName(), db.query("""
                select organization_id,member_role from organization_members where username=? order by organization_id
                """, (rs,n) -> new Membership(rs.getString(1), rs.getString(2)), user.getName()));
    }
}
