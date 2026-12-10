package dev.justapie.kurumi.bootstrap.rotation;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.vault.client.RestTemplateBuilder;
import org.springframework.vault.client.VaultEndpoint;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DatabaseRotationTest {
    @Test
    void keepsTransactionAndItsSessionUntilReturn(@TempDir Path directory) throws Exception {
        var wrapper = Files.writeString(directory.resolve("wrap-token"), "wrap-1");
        var now = new AtomicReference<>(Instant.EPOCH);
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(invocation -> now.get());
        var loginCount = new AtomicInteger();
        List<String> revoked = Collections.synchronizedList(new ArrayList<>());
        var bao = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bao.createContext("/v1/", exchange -> {
            String token = exchange.getRequestHeaders().getFirst("X-Vault-Token");
            String input = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String json = switch (exchange.getRequestURI().getPath()) {
                case "/v1/sys/wrapping/unwrap" -> ("wrap-" + (loginCount.get() + 1)).equals(token)
                        ? "{\"data\":{\"secret_id\":\"secret\"}}" : null;
                case "/v1/auth/approle/login" -> input.contains("role-id") && input.contains("secret")
                        ? "{\"auth\":{\"client_token\":\"session-" + loginCount.incrementAndGet()
                            + "\",\"lease_duration\":60,\"token_type\":\"service\"}}" : null;
                case "/v1/database/creds/kurumi-postgres" -> {
                    int id = loginCount.get();
                    yield ("session-" + id).equals(token) ? "{\"lease_id\":\"db/" + id
                            + "\",\"lease_duration\":3600,\"data\":{\"username\":\"user" + id + "\",\"password\":\"pw\"}}" : null;
                }
                case "/v1/auth/token/revoke-self" -> {
                    revoked.add(token);
                    yield "{}";
                }
                default -> null;
            };
            byte[] body = (json == null ? "{}" : json).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(json == null ? 403 : 200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        bao.start();
        var endpoint = VaultEndpoint.create("127.0.0.1", bao.getAddress().getPort());
        endpoint.setScheme("http");
        var sessions = new OpenBaoSessions(RestTemplateBuilder.builder().endpoint(endpoint), "role-id", wrapper, clock);
        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        try (var admin = DriverManager.getConnection(url, "sa", ""); var sql = admin.createStatement()) {
            sql.execute("create table events(id int)");
            for (int id : List.of(1, 3)) {
                sql.execute("create user user" + id + " password 'pw'");
                sql.execute("grant all on events to user" + id);
            }
            try (var source = new RotatingDataSource(sessions::login, () -> {
                var pool = new HikariConfig();
                pool.setJdbcUrl(url);
                pool.setMaximumPoolSize(2);
                pool.setMinimumIdle(0);
                pool.setConnectionTimeout(500);
                return pool;
            }, "kurumi-postgres", clock)) {
                try (var first = source.getConnection(); var ongoing = first.createStatement()) {
                    first.setAutoCommit(false);
                    ongoing.executeUpdate("insert into events values (1)");
                    now.set(Instant.EPOCH.plusSeconds(31)); // Parent token expires before the database lease.
                    Files.writeString(wrapper, "wrap-2");
                    source.refresh(); // user2 is deliberately absent in the database.
                    assertEquals(List.of("session-2"), revoked);
                    try (var stillOld = source.getConnection()) {
                        assertEquals("USER1", stillOld.getMetaData().getUserName());
                    }
                    Files.writeString(wrapper, "wrap-3");
                    source.refresh();
                    try (var fresh = source.getConnection()) {
                        assertEquals("USER3", fresh.getMetaData().getUserName());
                    }
                    assertFalse(revoked.contains("session-1"));
                    ongoing.executeUpdate("insert into events values (2)");
                    first.commit();
                }
                source.refresh();
                assertTrue(revoked.contains("session-1"));
                try (var rows = sql.executeQuery("select count(*) from events")) {
                    assertTrue(rows.next());
                    assertEquals(2, rows.getInt(1));
                }
            }
            assertTrue(revoked.contains("session-3"));
        } finally {
            bao.stop(0);
        }
    }
}
