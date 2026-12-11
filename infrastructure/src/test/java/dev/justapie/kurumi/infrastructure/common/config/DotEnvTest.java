package dev.justapie.kurumi.infrastructure.common.config;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class DotEnvTest {
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"spring.datasource.username=user",
            "SPRING_DATA_REDIS_PASSWORD=example", "DB_URL=postgresql://db/app?password=example",
            "DB_URL=postgresql://user:example@db/app", "DB_URL=jdbc:postgresql://db/app", "spring.config.import=file:other.env",
            "REDIS_HOST=localhost", "REDIS_PORT=6379", "SPRING_DATA_REDIS_PORT=65536"})
    void rejectsUnsupportedSettings(String input) throws Exception {
        Path file = Files.writeString(directory.resolve(".env"), input);
        assertThrows(IllegalArgumentException.class, () -> DotEnv.read(file));
    }

    @Test
    void acceptsMissingFileAndSupportedSettings() throws Exception {
        Path file = directory.resolve(".env");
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
    void reportsMalformedLinesWithoutExposingTheirContents() throws Exception {
        Path file = Files.writeString(directory.resolve(".env"), "DB_PASSWORD sample-secret");
        var error = assertThrows(IllegalArgumentException.class, () -> DotEnv.read(file));
        assertFalse(error.getMessage().contains("sample-secret"));
        assertNull(error.getCause());
    }
}
