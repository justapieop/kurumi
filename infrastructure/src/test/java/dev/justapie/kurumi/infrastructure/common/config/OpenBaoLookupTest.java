package dev.justapie.kurumi.infrastructure.common.config;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.data.redis.connection.jedis.JedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

public class OpenBaoLookupTest {
    @ParameterizedTest
    @ValueSource(strings = {"dev", "test"})
    public void localProfilesUseDirectCredentials(String profile, @TempDir Path directory) throws Exception {
        Path file = Files.writeString(directory.resolve(".env"), """
                DB_URL=postgresql://postgres.local:5432/kurumi
                DB_USERNAME=local-db
                DB_PASSWORD=local-db-password
                SPRING_DATA_REDIS_HOST=redis.local
                SPRING_DATA_REDIS_PORT=6380
                REDIS_USERNAME=local-cache
                REDIS_PASSWORD=local-cache-password
                """);
        boolean useUrl = profile.equals("dev");
        if (useUrl) Files.writeString(file, "REDIS_URL=redis://url.local:6381/2\n", java.nio.file.StandardOpenOption.APPEND);
        try (var context = new SpringApplicationBuilder(RedisConfiguration.class).web(WebApplicationType.NONE)
                .properties(DotEnv.read(file)).run("--spring.profiles.active=" + profile)) {
            var env = context.getEnvironment();
            assertEquals("false", env.getRequiredProperty("spring.cloud.vault.enabled"));
            assertEquals("jdbc:postgresql://postgres.local:5432/kurumi", env.getRequiredProperty("spring.datasource.url"));
            assertEquals("local-db", env.getRequiredProperty("spring.datasource.username"));
            assertEquals("local-db-password", env.getRequiredProperty("spring.datasource.password"));
            var factory = context.getBean(JedisConnectionFactory.class);
            var redis = factory.getStandaloneConfiguration();
            assertEquals(useUrl ? "url.local" : "redis.local", redis.getHostName());
            assertEquals(useUrl ? 6381 : 6380, redis.getPort());
            assertEquals(useUrl ? 2 : 0, redis.getDatabase());
            assertEquals("local-cache", redis.getUsername());
            assertArrayEquals("local-cache-password".toCharArray(), redis.getPassword().get());
            assertSame(factory, context.getBean(StringRedisTemplate.class).getConnectionFactory());
        }
    }

}
