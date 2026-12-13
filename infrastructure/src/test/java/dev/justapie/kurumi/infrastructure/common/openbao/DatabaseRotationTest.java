package dev.justapie.kurumi.infrastructure.common.openbao;

import dev.justapie.kurumi.infrastructure.common.CaptureServiceLogs;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class DatabaseRotationTest {
    @Test
    public void retriesRenewalAndReplacesSessionAtMaximumLifetime() {
        var vault = mock(VaultOperations.class);
        var session = new OpenBaoSessions.Session(vault, Instant.EPOCH, Duration.ofSeconds(60), true);
        var capped = new VaultResponse();
        capped.setAuth(Map.of("lease_duration", 25, "renewable", true));
        when(vault.write("auth/token/renew-self", Map.of()))
                .thenThrow(new IllegalStateException("unavailable")).thenReturn(capped);
        assertFalse(session.needsReplacement(Instant.EPOCH.plusSeconds(29)));
        verifyNoInteractions(vault);
        assertFalse(session.needsReplacement(Instant.EPOCH.plusSeconds(30)));
        assertTrue(session.needsReplacement(Instant.EPOCH.plusSeconds(35)));
        assertTrue(session.needsReplacement(Instant.EPOCH.plusSeconds(40)));
        verify(vault, times(2)).write("auth/token/renew-self", Map.of());
    }

    @Test
    public void persistentRenewalFailureLeavesTimeForNewLogin() {
        var vault = mock(VaultOperations.class);
        var session = new OpenBaoSessions.Session(vault, Instant.EPOCH, Duration.ofSeconds(60), true);
        when(vault.write("auth/token/renew-self", Map.of())).thenThrow(new IllegalStateException("unavailable"));
        assertFalse(session.needsReplacement(Instant.EPOCH.plusSeconds(30)));
        assertTrue(session.needsReplacement(Instant.EPOCH.plusSeconds(45)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "../other", "role/secret-id", "role%2Fother"})
    public void skipsRotationWithoutSafeLoginRole(String roleName, @TempDir Path directory) throws Exception {
        var secret = Files.writeString(directory.resolve("secret-id"), "original");
        var sessions = mock(OpenBaoSessions.class);
        when(sessions.secretFile()).thenReturn(secret);
        when(sessions.clock()).thenReturn(Clock.systemUTC());
        var session = mock(OpenBaoSessions.Session.class);
        when(session.roleName()).thenReturn(roleName);
        var source = mock(RotatingDataSource.class);
        when(source.withSession(any())).thenAnswer(call -> {
            Function<OpenBaoSessions.Session, ?> operation = call.getArgument(0);
            return operation.apply(session);
        });

        new SecretIdRotation(source, sessions).refresh();

        verify(session).roleName();
        verify(session, never()).vault();
        assertEquals("original", Files.readString(secret));
    }

    @ParameterizedTest
    @CaptureServiceLogs
    @ValueSource(booleans = {true, false})
    public void keepsTransactionAndItsSessionUntilReturn(boolean reusable, @TempDir Path directory,
                                                         CapturedOutput output) throws Exception {
        var wrapper = directory.resolve("wrap-token");
        var secret = directory.resolve("secret-id");
        if (reusable) Files.writeString(secret, "bootstrap-value\n");
        else Files.writeString(wrapper, "wrap-1");
        var renewals = new AtomicInteger();
        var now = new AtomicReference<>(Instant.EPOCH);
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(invocation -> now.get());
        var loginCount = new AtomicInteger();
        var issued = new AtomicInteger();
        var roleTtl = new AtomicInteger();
        var expectedSecret = new AtomicReference<>(reusable ? "bootstrap-value" : "secret");
        List<String> revoked = Collections.synchronizedList(new ArrayList<>());
        var bao = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bao.createContext("/v1/kurumi-config/data/prod/postgres", exchange -> {
            byte[] body = "{\"errors\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(404, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        bao.createContext("/v1/", exchange -> {
            String token = exchange.getRequestHeaders().getFirst("X-Vault-Token");
            String input = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String json = switch (exchange.getRequestURI().getPath()) {
                case "/v1/sys/wrapping/unwrap" -> ("wrap-" + (loginCount.get() + 1)).equals(token)
                        ? "{\"data\":{\"secret_id\":\"secret\"}}" : null;
                case "/v1/auth/approle/role/fixture-role" ->
                        "{\"data\":{\"secret_id_ttl\":" + roleTtl.get() + ",\"secret_id_num_uses\":100}}";
                case "/v1/auth/approle/role/fixture-role/secret-id" -> {
                    if (!"session-1".equals(token) || !"POST".equals(exchange.getRequestMethod())) yield null;
                    int attempt = issued.incrementAndGet();
                    if (attempt == 2) yield null;
                    yield "{\"data\":{\"secret_id\":\"replacement-" + attempt
                            + "\",\"secret_id_ttl\":60,\"secret_id_num_uses\":100}}";
                }
                case "/v1/auth/approle/login" -> input.contains("role-id") && input.contains(expectedSecret.get())
                        ? "{\"auth\":{\"client_token\":\"session-" + loginCount.incrementAndGet()
                            + "\",\"metadata\":" + (reusable ? "{\"role_name\":\"fixture-role\"}" : "null")
                            + ",\"renewable\":" + reusable + ",\"lease_duration\":60,\"token_type\":\"service\"}}" : null;
                case "/v1/auth/token/renew-self" -> {
                    if (!"session-1".equals(token)) yield null;
                    renewals.incrementAndGet();
                    yield "{\"auth\":{\"renewable\":true,\"lease_duration\":80}}";
                }
                case "/v1/database/creds/kurumi-postgres" -> {
                    int id = loginCount.get();
                    yield ("session-" + id).equals(token) ? "{\"lease_id\":\"db/" + id
                            + "\",\"lease_duration\":180,\"data\":{\"username\":\"user" + id + "\",\"password\":\"pw\"}}" : null;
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
        var configured = new ProductionConnections().openBaoSessions(new DefaultResourceLoader(),
                "127.0.0.1", bao.getAddress().getPort(), "http", "", "role-id", wrapper, reusable ? secret.toString() : "");
        var sessions = new OpenBaoSessions(configured.client(), "role-id", wrapper, clock, configured.secretFile());
        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        try (var admin = DriverManager.getConnection(url, "sa", ""); var sql = admin.createStatement()) {
            sql.execute("create table events(id int)");
            for (int id : List.of(1, 3)) {
                sql.execute("create user user" + id + " password 'pw'");
                sql.execute("grant all on events to user" + id);
            }
            try (var source = new RotatingDataSource(sessions::login, vault -> {
                var pool = new HikariConfig();
                pool.setPoolName("test-pg");
                pool.setJdbcUrl(OpenBaoResources.url(vault, "prod/postgres", "DB_URL", url));
                pool.setMaximumPoolSize(2);
                pool.setMinimumIdle(0);
                pool.setConnectionTimeout(500);
                return pool;
            }, vault -> "kurumi-postgres", clock)) {
                try (var first = source.getConnection(); var ongoing = first.createStatement()) {
                    first.setAutoCommit(false);
                    ongoing.executeUpdate("insert into events values (1)");
                    var rotation = new SecretIdRotation(source, sessions);
                    var checks = new OpenBaoHealth().openBaoCredentials(sessions, rotation);
                    rotation.refresh();
                    if (reusable) {
                        assertTrue(rotation.failed());
                        assertNull(rotation.lastIssued());
                        assertEquals(0, issued.get());
                        assertEquals("bootstrap-value", Files.readString(secret).strip());
                        rotation.refresh();
                        assertEquals(1, output.getAll().lines()
                                .filter(line -> line.contains("OpenBao SecretID rotation failed")).count());
                        roleTtl.set(600);
                        rotation.refresh();
                        assertThat(output.getAll()).contains("OpenBao SecretID rotation recovered after 2 failed attempts");
                        assertEquals("replacement-1", Files.readString(secret));
                        assertFalse(rotation.failed());
                        var firstLifetime = rotation.lastIssued();
                        assertEquals(Instant.EPOCH.plusSeconds(45), firstLifetime.warningAt());
                        assertEquals(Instant.EPOCH.plusSeconds(60), firstLifetime.expiresAt());
                        now.set(Instant.EPOCH.plusSeconds(29));
                        rotation.refresh();
                        assertEquals(1, issued.get());
                        now.set(Instant.EPOCH.plusSeconds(30));
                        rotation.refresh();
                        assertEquals(2, issued.get());
                        assertTrue(rotation.failed());
                        assertEquals(firstLifetime, rotation.lastIssued());
                        assertEquals("replacement-1", Files.readString(secret));
                        rotation.refresh();
                        assertFalse(rotation.failed());
                        assertEquals(Instant.EPOCH.plusSeconds(90), rotation.lastIssued().expiresAt());
                        assertEquals("replacement-3", Files.readString(secret));
                        expectedSecret.set("replacement-3");
                        assertEquals(1, loginCount.get());
                    } else {
                        assertNotNull(checks.getContributor("authentication"));
                        assertNull(checks.getContributor("secretIdRotation"));
                        assertNull(checks.getContributor("secretIdExpiration"));
                        assertEquals(0, issued.get());
                        assertFalse(Files.exists(secret));
                    }
                    now.set(Instant.EPOCH.plusSeconds(31)); // Parent token expires before the database lease.
                    if (reusable) {
                        source.refresh();
                        now.set(Instant.EPOCH.plusSeconds(70));
                        source.refresh();
                        assertEquals(1, renewals.get());
                        now.set(Instant.EPOCH.plusSeconds(71));
                        source.refresh();
                        assertEquals(2, renewals.get());
                        assertEquals(1, loginCount.get());
                        now.set(Instant.EPOCH.plusSeconds(90));
                    } else Files.writeString(wrapper, "wrap-2");
                    source.refresh(); // user2 is deliberately absent in the database.
                    assertEquals(List.of("session-2"), revoked);
                    assertThat(output.getAll()).contains("Pool test-pg#1 remains active")
                            .doesNotContain("PostgreSQL credentials rotated");
                    try (var stillOld = source.getConnection()) {
                        assertEquals("USER1", stillOld.getMetaData().getUserName());
                    }
                    if (!reusable) Files.writeString(wrapper, "wrap-3");
                    source.refresh();
                    try (var fresh = source.getConnection()) {
                        assertEquals("USER3", fresh.getMetaData().getUserName());
                    }
                    assertFalse(revoked.contains("session-1"));
                    assertThat(output.getAll()).contains("New connections use test-pg#2. Retiring test-pg#1")
                            .doesNotContain("Closing retired PostgreSQL pool test-pg#1");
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
            assertThat(output.getAll()).containsSubsequence(
                    "PostgreSQL credentials rotated (" + (reusable ? "lease midpoint" : "OpenBao session replacement") + ")",
                    "Closing retired PostgreSQL pool test-pg#1 after credential rotation",
                    "test-pg - Shutdown initiated", "Closing PostgreSQL pool test-pg#2 during data source shutdown")
                    .doesNotContain("bootstrap-value", "replacement-3", "session-1");
            if (reusable) {
                // Fresh application state and the Redis login path need no wrapper.
                configured.login(directory.resolve("missing-redis-wrapper")).revoke();
                assertEquals(4, loginCount.get());
                assertFalse(Files.exists(wrapper));
            }
        } finally {
            bao.stop(0);
        }
    }
}
