package dev.justapie.kurumi.infrastructure.common.openbao;

import dev.justapie.kurumi.infrastructure.common.CaptureServiceLogs;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import dev.justapie.kurumi.infrastructure.common.config.RedisConfiguration.RedisConnections;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.boot.test.system.CapturedOutput;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AppRoleRecoveryTest {
    @TempDir Path directory;
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicInteger postgresLeases = new AtomicInteger();
    private final AtomicInteger redisLeases = new AtomicInteger();
    private volatile int failureStatus;
    private HttpServer bao;
    private OpenBaoSessions sessions;
    private Path secret;
    private Path redisWrapper;

    @BeforeEach
    void start() throws Exception {
        secret = Files.writeString(directory.resolve("secret"), "original");
        redisWrapper = directory.resolve("redis-wrap");
        bao = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        bao.createContext("/v1/", this::respond);
        bao.start();
        var configured = new ProductionConnections().openBaoSessions(new DefaultResourceLoader(),
                "127.0.0.1", bao.getAddress().getPort(), "http", "", "role", directory.resolve("wrap"), secret.toString());
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(call -> now.get());
        sessions = new OpenBaoSessions(configured.client(), "role", directory.resolve("wrap"), clock, secret);
    }

    @AfterEach
    void stop() {
        bao.stop(0);
    }

    @Test
    void simultaneousPoolRefreshesRejectOnceAndRecoverAfterInternalRotation() throws Exception {
        var url = "jdbc:h2:mem:" + UUID.randomUUID();
        try (var redis = new RedisRotationTest.RedisEndpoint();
             var database = new RotatingDataSource(sessions::login, vault -> {
                 var config = new HikariConfig();
                 config.setJdbcUrl(url);
                 config.setMaximumPoolSize(2);
                 return config;
             }, vault -> "pg", sessions.clock());
             var cache = new RotatingRedisConnectionFactory(() -> sessions.login(redisWrapper),
                     (vault, credentials) -> new RedisConnections("127.0.0.1", redis.port(), 0, false, Duration.ofSeconds(5))
                             .factory(credentials.getUser(), credentials.getPassword()),
                     vault -> "redis", sessions.clock());
             var jdbc = database.getConnection();
             var jedis = cache.getConnection();
             var workers = Executors.newFixedThreadPool(2)) {
            assertEquals(2, attempts.get());
            now.set(Instant.EPOCH.plusSeconds(30));
            failureStatus = 400;
            var start = new CyclicBarrier(2);
            var pg = workers.submit(() -> { start.await(5, TimeUnit.SECONDS); database.refresh(); return null; });
            var rs = workers.submit(() -> { start.await(5, TimeUnit.SECONDS); cache.refresh(); return null; });
            pg.get(10, TimeUnit.SECONDS);
            rs.get(10, TimeUnit.SECONDS);
            for (int i = 0; i < 10; i++) {
                now.updateAndGet(time -> time.plusSeconds(5));
                database.refresh();
                cache.refresh();
            }
            assertEquals(3, attempts.get());
            assertEquals(1, postgresLeases.get());
            assertEquals(1, redisLeases.get());
            assertTrue(jdbc.isValid(2));
            assertEquals("PONG", jedis.ping());

            new SecretIdRotation(database, sessions).refresh();
            assertEquals("replacement", Files.readString(secret));
            database.refresh();
            cache.refresh();
            assertEquals(5, attempts.get());
            assertEquals(2, postgresLeases.get());
            assertEquals(2, redisLeases.get());
            assertTrue(jdbc.isValid(2));
            assertEquals("PONG", jedis.ping());
        }
    }

    @Test
    void wrappedLoginFailureOnlyClearsWhenThatPoolRecovers() throws IOException {
        var wrapper = Files.writeString(directory.resolve("wrap"), "pg-wrapper");
        var wrapped = new OpenBaoSessions(sessions.client(), "role", wrapper, sessions.clock(), null);
        var failure = assertThrows(OpenBaoSessions.LoginDeferredException.class, () -> wrapped.login(redisWrapper));
        assertFalse(failure.getMessage().contains(redisWrapper.toString()));
        assertNull(failure.getCause());
        wrapped.login().revoke();
        assertTrue(wrapped.authenticationFailed());
        Files.writeString(redisWrapper, "redis-wrapper");
        wrapped.login(redisWrapper).revoke();
        assertFalse(wrapped.authenticationFailed());
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403})
    void onlyChangedContentResumesLogins(int status) throws Exception {
        var health = new OpenBaoHealth().openBaoCredentials(sessions, mock(SecretIdRotation.class));
        var auth = (HealthIndicator) health.getContributor("authentication");
        failureStatus = status;
        assertThrows(OpenBaoSessions.LoginDeferredException.class, () -> sessions.login(redisWrapper));
        assertEquals(Status.DOWN, auth.health().getStatus());
        assertTrue(auth.health().getDetails().isEmpty());
        now.set(Instant.EPOCH.plusSeconds(3600));
        Files.writeString(secret, "original\r\n");
        assertThrows(OpenBaoSessions.LoginDeferredException.class, () -> sessions.login());
        assertEquals(1, attempts.get());
        var replacement = Files.writeString(directory.resolve("next"), "replacement");
        Files.move(replacement, secret, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        sessions.login().revoke();
        assertEquals(Status.UP, auth.health().getStatus());
        sessions.login(redisWrapper).revoke();
        assertEquals(3, attempts.get());
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 503})
    @CaptureServiceLogs
    void transientFailureBackoffIsSharedBoundedAndResetBySuccess(int status, CapturedOutput output) {
        failureStatus = status;
        for (int delay : new int[]{5, 10, 20, 40, 60, 60}) {
            var error = assertThrows(OpenBaoSessions.LoginDeferredException.class, () -> sessions.login());
            assertNull(error.getCause());
            assertFalse(error.getMessage().contains("private-response"));
            assertTrue(sessions.authenticationFailed());
            now.updateAndGet(time -> time.plusSeconds(delay - 1));
            assertThrows(OpenBaoSessions.LoginDeferredException.class, () -> sessions.login(redisWrapper));
            now.updateAndGet(time -> time.plusSeconds(1));
        }
        assertEquals(6, attempts.get());
        failureStatus = 0;
        sessions.login(redisWrapper).revoke();
        assertFalse(sessions.authenticationFailed());
        assertEquals(1, output.getAll().lines().filter(line -> line.contains("OpenBao AppRole login failed")).count());
        assertTrue(output.getAll().contains("OpenBao AppRole login recovered after 6 failed attempts in 195000 ms"));
        assertFalse(output.getAll().contains("private-response"));
        failureStatus = status;
        assertThrows(OpenBaoSessions.LoginDeferredException.class, () -> sessions.login());
        now.updateAndGet(time -> time.plusSeconds(5));
        failureStatus = 0;
        sessions.login(redisWrapper).revoke();
        assertEquals(9, attempts.get());
    }

    private void respond(HttpExchange exchange) throws IOException {
        var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        int status = 200;
        String json;
        switch (exchange.getRequestURI().getPath()) {
            case "/v1/sys/wrapping/unwrap" -> json = "{\"data\":{\"secret_id\":\"unwrapped\"}}";
            case "/v1/auth/approle/login" -> {
                int id = attempts.incrementAndGet();
                if (failureStatus != 0 && !body.contains("replacement")) {
                    status = failureStatus;
                    json = "{\"errors\":[\"private-response\"]}";
                } else {
                    json = """
                            {"auth":{"client_token":"session-%d","lease_duration":600,"token_type":"service",
                            "metadata":{"role_name":"app"}}}
                            """.formatted(id);
                }
            }
            case "/v1/auth/approle/role/app", "/v1/auth/approle/role/app/secret-id" -> json = """
                    {"data":{"secret_id_ttl":600,"secret_id_num_uses":100,"secret_id":"replacement"}}
                    """;
            case "/v1/database/creds/pg" -> {
                postgresLeases.incrementAndGet();
                json = """
                        {"lease_id":"pg","lease_duration":60,"data":{"username":"sa","password":"pw"}}
                        """;
            }
            case "/v1/database/creds/redis" -> {
                redisLeases.incrementAndGet();
                json = """
                        {"lease_id":"redis","lease_duration":60,"data":{"username":"kurumi-old","password":"old"}}
                        """;
            }
            case "/v1/auth/token/revoke-self" -> json = "{}";
            default -> { status = 404; json = "{}"; }
        }
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) { out.write(bytes); }
    }
}
