package dev.justapie.kurumi.bootstrap.rotation;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.VaultVersionedKeyValueOperations;
import org.springframework.vault.support.Versioned;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RedisRotationTest {
    @Test
    void keepsInFlightCommandAndUsesVerifiedPasswordOnReconnect() throws Exception {
        var vault = mock(VaultOperations.class);
        var kv = mock(VaultVersionedKeyValueOperations.class);
        when(vault.opsForVersionedKeyValue("kurumi-config")).thenReturn(kv);
        var entry = new AtomicReference<>(secret(1, "old"));
        when(kv.get("prod/redis")).thenAnswer(invocation -> entry.get());
        try (var redis = new RedisEndpoint(); var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var settings = new ProductionConnections.RedisConnections(
                    "127.0.0.1", redis.port(), 0, false, Duration.ofSeconds(10));
            var credentials = new RotatingRedisCredentials(() -> vault, "prod", settings::probe);
            var client = settings.factory(credentials::current);
            try {
                client.afterPropertiesSet();
                redis.holdNextPing.set(true);
                var pending = workers.submit(() -> {
                    try (var connection = client.getConnection()) {
                        return connection.ping();
                    }
                });
                try {
                    assertTrue(redis.entered.await(5, TimeUnit.SECONDS));
                    entry.set(secret(2, "incorrect"));
                    credentials.refresh();
                    assertArrayEquals("old".toCharArray(), credentials.current().getPassword());
                    entry.set(secret(3, "new"));
                    credentials.refresh();
                    assertArrayEquals("new".toCharArray(), credentials.current().getPassword());
                    redis.passwords.remove("old");
                    // The first socket is busy, so this command needs another authenticated connection.
                    try (var fresh = client.getConnection()) {
                        assertEquals("PONG", fresh.ping());
                    }
                    assertEquals("new", redis.lastAuthenticated.get());
                } finally {
                    redis.release.countDown();
                }
                assertEquals("PONG", pending.get(5, TimeUnit.SECONDS));
            } finally {
                client.destroy();
            }
        }
    }

    private static Versioned<Map<String, Object>> secret(int version, String password) {
        return Versioned.create(Map.of("username", "kurumi", "password", password), Versioned.Version.from(version));
    }

    // Minimal RESP endpoint to exercise the actual Jedis authentication and reconnect paths.
    static final class RedisEndpoint implements AutoCloseable {
        private final ServerSocket server;
        final Set<String> passwords = ConcurrentHashMap.newKeySet();
        final AtomicReference<String> lastAuthenticated = new AtomicReference<>();
        final Map<String, String> values = new ConcurrentHashMap<>();
        final AtomicBoolean holdNextPing = new AtomicBoolean();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        RedisEndpoint() throws IOException {
            passwords.addAll(List.of("old", "new"));
            server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            Thread.startVirtualThread(() -> {
                while (!server.isClosed()) {
                    try {
                        var socket = server.accept();
                        Thread.startVirtualThread(() -> serve(socket));
                    } catch (IOException ex) {
                        if (!server.isClosed()) throw new UncheckedIOException(ex);
                    }
                }
            });
        }

        int port() { return server.getLocalPort(); }

        private void serve(Socket socket) {
            // ISO-8859-1 maps each RESP payload byte to one char, including serialized cache values.
            try (socket; var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                 var out = new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.ISO_8859_1)) {
                boolean authenticated = false;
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
                        authenticated = args.size() > user + 1 && args.get(user).equals("kurumi")
                                && passwords.contains(args.get(user + 1));
                        if (authenticated) lastAuthenticated.set(args.get(user + 1));
                        if (!authenticated) result = "-WRONGPASS invalid credentials";
                        else if (command.equals("HELLO")) result = "%3\r\n+server\r\n+redis\r\n+version\r\n+7.2.0\r\n+proto\r\n:3";
                    } else if (!authenticated) {
                        result = "-NOAUTH authentication required";
                    } else if (command.equals("PING")) {
                        if (holdNextPing.compareAndSet(true, false)) {
                            entered.countDown();
                            release.await(8, TimeUnit.SECONDS);
                        }
                        result = "+PONG";
                    } else if (command.equals("GET")) {
                        String value = values.get(args.get(1));
                        result = value == null ? "$-1" : "$" + value.length() + "\r\n" + value;
                    } else if (command.equals("SET")) {
                        values.put(args.get(1), args.get(2));
                    } else if (command.equals("DEL")) {
                        result = values.remove(args.get(1)) == null ? ":0" : ":1";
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
            release.countDown();
            server.close();
        }
    }
}
