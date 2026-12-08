package io.ledgerlog.registration;

import java.security.Principal;
import java.sql.*;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Component
@Profile("api")
class ConsoleData {
    final JdbcTemplate db;
    ConsoleData(JdbcTemplate db) { this.db=db; }

    String role(Principal actor,String org) {
        return db.queryForList("select member_role from organization_members where organization_id=? and username=?",
                String.class,org,actor.getName()).stream().findFirst().orElseThrow(()->new ResponseStatusException(FORBIDDEN));
    }
    static Map<String,Object> row(ResultSet rs,int index) throws SQLException {
        var data=new LinkedHashMap<String,Object>();
        for (int i=1;i<=rs.getMetaData().getColumnCount();i++) {
            String[] parts=rs.getMetaData().getColumnLabel(i).toLowerCase(Locale.ROOT).split("_");
            var field=new StringBuilder(parts[0]);
            for (int k=1;k<parts.length;k++) field.append(Character.toUpperCase(parts[k].charAt(0))).append(parts[k].substring(1));
            Object value=rs.getObject(i);
            if(value instanceof Timestamp time) value=time.toInstant().toString();
            if(value instanceof java.time.OffsetDateTime time) value=time.toInstant().toString();
            data.put(field.toString(),value);
        }
        return data;
    }
    List<Map<String,Object>> rows(String sql,Object... args) { return db.query(sql,ConsoleData::row,args); }
    Map<String,Object> one(String sql,Object... args) {
        return rows(sql,args).stream().findFirst().orElseThrow(()->new ResponseStatusException(NOT_FOUND));
    }
}
