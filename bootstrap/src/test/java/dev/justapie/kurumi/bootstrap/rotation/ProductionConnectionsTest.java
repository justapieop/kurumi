package dev.justapie.kurumi.bootstrap.rotation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.CacheEvict;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.VaultVersionedKeyValueOperations;
import org.springframework.vault.support.VaultResponse;
import org.springframework.vault.support.Versioned;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProductionConnectionsTest {
    @TestConfiguration(proxyBeanMethods = false)
    static class SessionsFixture {
        @Bean
        CachedService cachedService() {
            return new CachedService();
        }
        @Bean
        @Primary
        OpenBaoSessions fixtureSessions(VaultOperations vault) {
            var sessions = mock(OpenBaoSessions.class);
            var clock = Clock.systemUTC();
            when(sessions.clock()).thenReturn(clock);
            when(sessions.login()).thenReturn(new OpenBaoSessions.Session(vault, clock.instant().plusSeconds(600)));
            return sessions;
        }
    }

    static class CachedService {
        private final AtomicInteger calls = new AtomicInteger();

        @Cacheable("example")
        public int load(String key) { return calls.incrementAndGet(); }

        @CacheEvict("example")
        public void evict(String key) {}
    }

    @Test
    void productionClientsUseOpenBaoAndRefreshOnSchedule(@TempDir Path directory) throws Exception {
        var vault = mock(VaultOperations.class);
        var lease = new VaultResponse();
        lease.setLeaseDuration(600);
        lease.setData(Map.of("username", "leased_user", "password", "pw"));
        when(vault.read("database/creds/kurumi-postgres")).thenReturn(lease);
        var kv = mock(VaultVersionedKeyValueOperations.class);
        when(vault.opsForVersionedKeyValue("kurumi-config")).thenReturn(kv);
        var entry = new AtomicReference<>(redisSecret(1, "old"));
        when(kv.get("prod/redis")).thenAnswer(invocation -> entry.get());

        // Exercise PEM trust-store setup without contacting an external service.
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init((java.security.KeyStore) null);
        var ca = ((X509TrustManager) trust.getTrustManagers()[0]).getAcceptedIssuers()[0];
        String pem = Base64.getMimeEncoder().encodeToString(ca.getEncoded());
        var caFile = Files.writeString(directory.resolve("ca.pem"), "-----BEGIN CERTIFICATE-----\n" + pem + "\n-----END CERTIFICATE-----\n");

        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        try (var admin = DriverManager.getConnection(url, "sa", ""); var sql = admin.createStatement();
             var endpoint = new RedisRotationTest.RedisEndpoint()) {
            sql.execute("create user leased_user password 'pw'");
            try (var context = new SpringApplicationBuilder(ProductionConnections.class, SessionsFixture.class)
                    .web(WebApplicationType.NONE)
                    .initializers(ctx -> ctx.getBeanFactory().registerSingleton("testVault", vault))
                    .run("--spring.profiles.active=prod", "--OPENBAO_ENVIRONMENT=prod", "--DB_URL=" + url,
                            "--OPENBAO_CA_RESOURCE=" + caFile.toUri(), "--OPENBAO_ROLE_ID=role",
                            "--DB_USERNAME=ignored", "--DB_PASSWORD=ignored", "--REDIS_PASSWORD=ignored",
                            "--spring.data.redis.host=127.0.0.1", "--spring.data.redis.port=" + endpoint.port(),
                            "--kurumi.rotation.poll-interval=100ms")) {
                try (var connection = context.getBean(DataSource.class).getConnection()) {
                    assertEquals("LEASED_USER", connection.getMetaData().getUserName());
                }
                var service = context.getBean(CachedService.class);
                assertEquals(1, service.load("item"));
                assertTrue(endpoint.values.containsKey("kurumi::example::item"));
                entry.set(redisSecret(2, "new"));
                await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                        assertArrayEquals("new".toCharArray(), context.getBean(RotatingRedisCredentials.class).current().getPassword()));
                assertEquals(1, service.load("item"));
                service.evict("item");
                assertEquals(2, service.load("item"));
            }
        }
    }

    private static Versioned<Map<String, Object>> redisSecret(int version, String password) {
        return Versioned.create(Map.of("username", "kurumi", "password", password), Versioned.Version.from(version));
    }
}
