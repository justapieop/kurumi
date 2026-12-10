package dev.justapie.kurumi.bootstrap;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Configuration;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OpenBaoLookupTest {
    @Configuration(proxyBeanMethods = false)
    static class Config {}

    @ParameterizedTest
    @ValueSource(strings = {"dev", "test"})
    void localProfilesUseDirectCredentials(String profile, @TempDir Path directory) throws Exception {
        Path file = Files.writeString(directory.resolve(".env"), """
                DB_USERNAME=local-db
                DB_PASSWORD=local-db-password
                REDIS_USERNAME=local-cache
                REDIS_PASSWORD=local-cache-password
                """);
        try (var context = new SpringApplicationBuilder(Config.class).web(WebApplicationType.NONE)
                .properties(DotEnv.read(file)).run("--spring.profiles.active=" + profile)) {
            var env = context.getEnvironment();
            assertEquals("false", env.getRequiredProperty("spring.cloud.vault.enabled"));
            assertEquals("local-db", env.getRequiredProperty("spring.datasource.username"));
            assertEquals("local-db-password", env.getRequiredProperty("spring.datasource.password"));
            assertEquals("local-cache", env.getRequiredProperty("spring.data.redis.username"));
            assertEquals("local-cache-password", env.getRequiredProperty("spring.data.redis.password"));
        }
    }

    @Test
    void importsDatabaseAndRedisCredentialsViaAppRole(@TempDir Path authDir) throws Exception {
        Path tokenFile = Files.writeString(authDir.resolve("wrap-token"), "test-wrapper");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String token = exchange.getRequestHeaders().getFirst("X-Vault-Token");
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String json = switch (path) {
                case "/v1/sys/wrapping/unwrap" -> "test-wrapper".equals(token)
                        ? "{\"data\":{\"secret_id\":\"test-secret-id\"}}" : null;
                case "/v1/auth/approle/login" -> request.contains("test-role-id") && request.contains("test-secret-id")
                        ? "{\"auth\":{\"client_token\":\"test-session\",\"lease_duration\":3600}}" : null;
                case "/v1/sys/internal/ui/mounts/kurumi-config/prod/redis" ->
                        "{\"data\":{\"path\":\"kurumi-config/\",\"type\":\"kv\",\"options\":{\"version\":\"2\"}}}";
                case "/v1/database/creds/kurumi-postgres" -> "test-session".equals(token)
                        ? "{\"lease_id\":\"database/creds/kurumi-postgres/test\",\"lease_duration\":3600,\"renewable\":true,\"data\":{\"username\":\"pg-user\",\"password\":\"pg-pass\"}}" : null;
                case "/v1/kurumi-config/data/prod/redis" -> "test-session".equals(token)
                        ? "{\"data\":{\"data\":{\"username\":\"cache-user\",\"password\":\"cache-pass\"}}}" : null;
                case "/v1/sys/leases/revoke", "/v1/auth/token/revoke-self" -> "{}";
                default -> null;
            };
            byte[] body = (json == null ? "{}" : json).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(json == null ? 404 : 200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try (var context = new SpringApplicationBuilder(Config.class).web(WebApplicationType.NONE)
                .run("--spring.profiles.active=prod", "--OPENBAO_ENVIRONMENT=prod",
                        "--DB_USERNAME=ignored", "--DB_PASSWORD=ignored",
                        "--REDIS_USERNAME=ignored", "--REDIS_PASSWORD=ignored",
                        "--OPENBAO_WRAP_TOKEN_FILE=" + tokenFile, "--OPENBAO_ROLE_ID=test-role-id",
                        "--spring.cloud.vault.uri=http://127.0.0.1:" + server.getAddress().getPort(),
                        "--spring.cloud.vault.ssl.trust-store=")) {
            var env = context.getEnvironment();
            assertEquals("pg-user", env.getRequiredProperty("spring.datasource.username"));
            assertEquals("pg-pass", env.getRequiredProperty("spring.datasource.password"));
            assertEquals("cache-user", env.getRequiredProperty("spring.data.redis.username"));
            assertEquals("cache-pass", env.getRequiredProperty("spring.data.redis.password"));
        } finally {
            server.stop(0);
        }
    }
}
