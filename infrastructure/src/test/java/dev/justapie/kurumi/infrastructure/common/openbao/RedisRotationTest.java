package dev.justapie.kurumi.infrastructure.common.openbao;

import dev.justapie.kurumi.infrastructure.common.CaptureServiceLogs;

import dev.justapie.kurumi.infrastructure.common.config.RedisConfiguration.RedisConnections;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class RedisRotationTest {
    @Test
    @CaptureServiceLogs
    public void keepsInFlightCommandUntilItsLeaseCanBeRevokedAndRoutesNewBorrowsToVerifiedLease(
            CapturedOutput output) throws Exception {
        var original = mock(VaultOperations.class);
        var invalid = mock(VaultOperations.class);
        var replacement = mock(VaultOperations.class);
        when(original.read("database/creds/kurumi-redis")).thenReturn(lease("kurumi-old", "old"));
        when(invalid.read("database/creds/kurumi-redis")).thenReturn(lease("kurumi-new", "incorrect"));
        when(replacement.read("database/creds/kurumi-redis")).thenReturn(lease("kurumi-new", "new"));

        var time = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(call -> time.get());
        var renewal = new VaultResponse();
        renewal.setAuth(Map.of("lease_duration", 40, "renewable", true));
        when(original.write("auth/token/renew-self", Map.of())).thenReturn(renewal);
        var sessions = new ArrayDeque<>(List.of(
                new OpenBaoSessions.Session(original, time.get(), Duration.ofSeconds(40), true),
                new OpenBaoSessions.Session(invalid, time.get(), Duration.ofSeconds(300), false),
                new OpenBaoSessions.Session(replacement, time.get(), Duration.ofSeconds(300), false)));
        try (var redis = new RedisEndpoint(); var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            when(original.write(eq("auth/token/revoke-self"), anyMap())).thenAnswer(call -> {
                redis.credentials.remove("kurumi-old");
                return null;
            });
            var settings = new RedisConnections(
                    "127.0.0.1", redis.port(), 0, false, Duration.ofSeconds(10));
            try (var client = new RotatingRedisConnectionFactory(sessions::remove,
                    (vault, credentials) -> settings.factory(credentials.getUser(), credentials.getPassword()),
                    vault -> "kurumi-redis", clock)) {
                redis.holdNextPing.set(true);
                var pending = workers.submit(() -> {
                    try (var connection = client.getConnection()) {
                        return connection.ping();
                    }
                });
                try {
                    assertTrue(redis.entered.await(5, TimeUnit.SECONDS));
                    time.updateAndGet(now -> now.plusSeconds(19));
                    client.refresh();
                    verifyNoInteractions(invalid, replacement);

                    time.updateAndGet(now -> now.plusSeconds(1));
                    client.refresh();
                    verify(original).write("auth/token/renew-self", Map.of());
                    verifyNoInteractions(invalid, replacement);

                    time.updateAndGet(now -> now.plusSeconds(10));
                    client.refresh();
                    verify(invalid).write("auth/token/revoke-self", Map.of());
                    assertThat(output.getAll()).contains("Client Jedis-1 remains active")
                            .doesNotContain("Redis credentials rotated");
                    try (var fresh = client.getConnection()) {
                        assertEquals("PONG", fresh.ping());
                    }
                    assertEquals("kurumi-old", redis.lastAuthenticated.get());

                    client.refresh();
                    try (var fresh = client.getConnection()) {
                        assertEquals("PONG", fresh.ping());
                    }
                    assertEquals("kurumi-new", redis.lastAuthenticated.get());
                    verify(original, never()).write(eq("auth/token/revoke-self"), anyMap());
                    assertThat(output.getAll()).contains("New connections use Jedis-2. Retiring Jedis-1")
                            .doesNotContain("Closing retired Redis client Jedis-1");
                } finally {
                    redis.release.countDown();
                }
                assertEquals("PONG", pending.get(5, TimeUnit.SECONDS));
                client.refresh();
                verify(original).write("auth/token/revoke-self", Map.of());
                assertFalse(redis.credentials.containsKey("kurumi-old"));
                verify(replacement, never()).write(eq("auth/token/revoke-self"), anyMap());
            }
            verify(replacement).write("auth/token/revoke-self", Map.of());
            assertThat(output.getAll()).containsSubsequence("Redis credentials rotated (lease midpoint)",
                    "Closing retired Redis client Jedis-1 after credential rotation",
                    "Closing Redis client Jedis-2 during connection factory shutdown")
                    .doesNotContain("kurumi-old", "kurumi-new", "incorrect");
        }
    }

    public static VaultResponse lease(String username, String password) {
        var response = new VaultResponse();
        response.setLeaseId("database/creds/kurumi-redis/" + username);
        response.setLeaseDuration(60);
        response.setData(Map.of("username", username, "password", password));
        return response;
    }

    // Minimal RESP endpoint to exercise the actual Jedis authentication and reconnect paths.
    public static final class RedisEndpoint implements AutoCloseable {
        private final ServerSocket server;
        private final Map<String, String> credentials = new ConcurrentHashMap<>(Map.of("kurumi-old", "old", "kurumi-new", "new"));
        public final AtomicReference<String> lastAuthenticated = new AtomicReference<>();
        public final Map<String, String> values = new ConcurrentHashMap<>();
        private final AtomicBoolean holdNextPing = new AtomicBoolean();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        public RedisEndpoint() throws IOException {
            this.server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            Thread.startVirtualThread(() -> {
                while (!this.server.isClosed()) {
                    try {
                        var socket = this.server.accept();
                        Thread.startVirtualThread(() -> this.serve(socket));
                    } catch (IOException ex) {
                        if (!this.server.isClosed()) throw new UncheckedIOException(ex);
                    }
                }
            });
        }

        public int port() { return this.server.getLocalPort(); }

        private void serve(Socket socket) {
            // ISO-8859-1 maps each RESP payload byte to one char, including serialized cache values.
            try (socket; var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                 var out = new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.ISO_8859_1)) {
                String authenticatedUser = null;
                String header;
                while ((header = in.readLine()) != null) {
                    var args = new ArrayList<String>();
                    int count = Integer.parseInt(header.substring(1));
                    for (int i = 0; i < count; i++) {
                        int length = Integer.parseInt(in.readLine().substring(1));
                        char[] payload = new char[length];
                        for (int offset = 0; offset < length;) {
                            int n = in.read(payload, offset, length - offset);
                            if (n < 0) throw new EOFException();
                            offset += n;
                        }
                        in.readLine();
                        args.add(new String(payload));
                    }
                    String command = args.getFirst().toUpperCase(Locale.ROOT);
                    String result = "+OK";
                    if (command.equals("HELLO") || command.equals("AUTH")) {
                        int user = command.equals("AUTH") ? 1 : 3;
                        boolean authenticated = args.size() > user + 1
                                && args.get(user + 1).equals(this.credentials.get(args.get(user)));
                        authenticatedUser = authenticated ? args.get(user) : null;
                        if (authenticated) this.lastAuthenticated.set(authenticatedUser);
                        if (!authenticated) result = "-WRONGPASS invalid credentials";
                        else if (command.equals("HELLO")) result = "%3\r\n+server\r\n+redis\r\n+version\r\n+7.2.0\r\n+proto\r\n:3";
                    } else if (authenticatedUser == null || !this.credentials.containsKey(authenticatedUser)) {
                        result = "-NOAUTH authentication required";
                    } else if (command.equals("PING")) {
                        if (this.holdNextPing.compareAndSet(true, false)) {
                            this.entered.countDown();
                            this.release.await(8, TimeUnit.SECONDS);
                        }
                        result = this.credentials.containsKey(authenticatedUser) ? "+PONG" : "-NOAUTH user revoked";
                    } else if (command.equals("GET")) {
                        String value = this.values.get(args.get(1));
                        result = value == null ? "$-1" : "$" + value.length() + "\r\n" + value;
                    } else if (command.equals("SET")) {
                        this.values.put(args.get(1), args.get(2));
                    } else if (command.equals("DEL")) {
                        result = this.values.remove(args.get(1)) == null ? ":0" : ":1";
                    }
                    out.write(result + "\r\n");
                    out.flush();
                }
            } catch (IOException ex) {
                // Jedis can disconnect immediately after a rejected login.
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void close() throws IOException {
            this.release.countDown();
            this.server.close();
        }
    }
}
