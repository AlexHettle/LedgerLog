package io.ledgerlog.registration;

import com.fasterxml.jackson.databind.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.sql.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import static org.junit.jupiter.api.Assertions.*;

class StackSession {
    static final String ORGANIZATION = System.getenv().getOrDefault("LEDGERLOG_SUITE_SCOPE", "local");
    static final String USER = System.getenv().getOrDefault("LEDGERLOG_SUITE_SCOPE", "admin");
    static Connection database() throws Exception {
        return DriverManager.getConnection("jdbc:postgresql://postgres:5432/ledgerlog?connectTimeout=5&socketTimeout=15",
                "ledgerlog_owner", Files.readString(Path.of("/run/test-db/spring.datasource.password")).strip());
    }
    static JdbcTemplate jdbc(Connection c) {
        return new JdbcTemplate(new SingleConnectionDataSource(c, true));
    }

    final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .connectTimeout(Duration.ofSeconds(5)).build();
    static final URI API = URI.create("http://frontend:8080/api/v1/");
    private String header;
    private String csrf;

    JsonNode send(String path, String method, String data, String contentType, int status) throws Exception {
        return json.readTree(sendBytes(path,method,data,contentType,status));
    }
    byte[] sendBytes(String path,String method,String data,String contentType,int status) throws Exception {
        var request = HttpRequest.newBuilder(API.resolve(path)).timeout(Duration.ofSeconds(15))
                .header("X-Organization-Id", ORGANIZATION);
        if (csrf != null) request.header(header, csrf);
        if (contentType != null) request.header("Content-Type", contentType);
        var response = http.send(request.method(method, data == null ? HttpRequest.BodyPublishers.noBody() :
                HttpRequest.BodyPublishers.ofString(data)).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(status, response.statusCode(), method + " " + path);
        return response.body();
    }

    private void refreshCsrf() throws Exception {
        var token = send("auth/csrf", "GET", null, null, 200);
        header = token.required("headerName").asText();
        csrf = token.required("token").asText();
    }

    JsonNode post(String path, Object data, int status) throws Exception {
        return send(path, "POST", json.writeValueAsString(data), "application/json", status);
    }

    void login() throws Exception {
        refreshCsrf();
        String password = Files.readString(Path.of("/run/test-bootstrap/bootstrap.password")).strip();
        send("auth/login", "POST", "username=" + URLEncoder.encode(USER,StandardCharsets.UTF_8) + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8),
                "application/x-www-form-urlencoded", 204);
        refreshCsrf();
    }

}
