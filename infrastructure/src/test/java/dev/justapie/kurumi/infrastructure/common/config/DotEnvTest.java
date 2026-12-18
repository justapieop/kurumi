package dev.justapie.kurumi.infrastructure.common.config;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

public class DotEnvTest {
    @TempDir protected Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"spring.datasource.username=user",
            "PUBLIC_BASE_URL=http://kurumi.example", "PUBLIC_BASE_URL=https://user:secret@kurumi.example",
            "PUBLIC_BASE_URL=https://kurumi.example/path", "PUBLIC_BASE_URL=https://kurumi.example?redirect=a",
            "PUBLIC_BASE_URL=https://kurumi.example:65536", "PUBLIC_BASE_URL=//kurumi.example",
            "SPRING_DATA_REDIS_PASSWORD=example", "DB_URL=postgresql://db/app?password=example",
            "DB_URL=postgresql://user:example@db/app", "DB_URL=jdbc:postgresql://db/app", "spring.config.import=file:other.env",
            "REDIS_HOST=localhost", "REDIS_PORT=6379", "SPRING_DATA_REDIS_PORT=65536",
            "OPENBAO_SCHEME=ftp", "OPENBAO_PORT=0", "OPENBAO_PORT=65536", "OPENBAO_TOKEN=secret",
            "REDIS_URL=redis://user:password@local", "REDIS_URL=http://cache", "REDIS_URL=redis://cache:65536",
            "REDIS_URL=redis://cache/-1", "REDIS_URL=redis://cache/0?password=example", "OPENBAO_ROLE_NAME=kurumi-prod"})
    public void rejectsUnsupportedSettings(String input) throws Exception {
        Path file = Files.writeString(this.directory.resolve(".env"), input);
        assertThrows(IllegalArgumentException.class, () -> DotEnv.read(file));
    }

    @Test
    public void acceptsPublicOriginForOAuthCallbacks() throws Exception {
        var file = Files.writeString(this.directory.resolve(".env"), "PUBLIC_BASE_URL=https://kurumi.example");
        assertEquals("https://kurumi.example", DotEnv.read(file).getProperty("PUBLIC_BASE_URL"));
    }

    @Test
    public void acceptsRedisUrlWithTlsAndDatabase() throws Exception {
        var file = Files.writeString(this.directory.resolve(".env"), "REDIS_URL=rediss://cache.local:6380/3");
        var settings = DotEnv.read(file);
        assertEquals(new RedisEndpoint("cache.local", 6380, true, 3),
                RedisEndpoint.parse(settings.getProperty("REDIS_URL")));
        assertEquals(new RedisEndpoint("cache.local", 6379, false, null), RedisEndpoint.parse("redis://cache.local"));
    }

    @Test
    public void acceptsOpenBaoSettingsWithoutLocalDatabaseUrl() throws Exception {
        Path file = Files.writeString(this.directory.resolve(".env"), """
                PROFILE=prod
                OPENBAO_SCHEME=http
                OPENBAO_HOST=127.0.0.1
                OPENBAO_PORT=8200
                OPENBAO_CA_RESOURCE=file:/run/secrets/ca.pem
                OPENBAO_ROLE_ID=kurumi
                OPENBAO_SECRET_ID_FILE=/run/secrets/secret-id
                OPENBAO_WRAP_TOKEN_FILE=/run/secrets/postgres
                OPENBAO_REDIS_WRAP_TOKEN_FILE=/run/secrets/redis
                """);
        var settings = DotEnv.read(file);
        assertEquals("http", settings.getProperty("OPENBAO_SCHEME"));
        assertEquals("127.0.0.1", settings.getProperty("OPENBAO_HOST"));
        assertEquals("8200", settings.getProperty("OPENBAO_PORT"));
        assertEquals("/run/secrets/redis", settings.getProperty("OPENBAO_REDIS_WRAP_TOKEN_FILE"));
    }

    @Test
    public void acceptsMissingFileAndSupportedSettings() throws Exception {
        Path file = this.directory.resolve(".env");
        assertTrue(DotEnv.read(file).isEmpty());
        String url = "postgresql://db:5432/app?sslmode=verify-full";
        Files.writeString(file, """
                PROFILE=dev # local profile
                PORT=8081
                DB_URL="%s"
                DB_PASSWORD="sample#=value"
                REDIS_PASSWORD=
                """.formatted(url));
        var settings = DotEnv.read(file);
        assertEquals("dev", settings.getProperty("PROFILE"));
        assertEquals(url, settings.getProperty("DB_URL"));
        assertEquals("sample#=value", settings.getProperty("DB_PASSWORD"));
        assertEquals("", settings.getProperty("REDIS_PASSWORD"));
    }

    @Test
    public void reportsMalformedLinesWithoutExposingTheirContents() throws Exception {
        Path file = Files.writeString(this.directory.resolve(".env"), "DB_PASSWORD sample-secret");
        var error = assertThrows(IllegalArgumentException.class, () -> DotEnv.read(file));
        assertFalse(error.getMessage().contains("sample-secret"));
        assertNull(error.getCause());
    }
}
