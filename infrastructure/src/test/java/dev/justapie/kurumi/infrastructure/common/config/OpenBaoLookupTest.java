package dev.justapie.kurumi.infrastructure.common.config;

import java.nio.file.Files;
import java.nio.file.Path;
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

}
