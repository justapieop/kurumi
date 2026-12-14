package dev.justapie.kurumi.infrastructure.common.openbao;

import java.nio.file.Files;
import com.nimbusds.jose.util.Base64URL;
import java.security.KeyPairGenerator;
import java.security.KeyFactory;
import java.security.spec.EncodedKeySpec;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import com.nimbusds.jwt.SignedJWT;
import dev.justapie.kurumi.application.token.ports.out.TokenSigner;
import dev.justapie.kurumi.infrastructure.common.config.RedisConfiguration;
import dev.justapie.kurumi.infrastructure.common.security.TokenSigning;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.Signature;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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

public class ProductionConnectionsTest {
    @TestConfiguration(proxyBeanMethods = false)
    public static class SessionsFixture {
        @Bean
        public SimpleMeterRegistry registry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        public CachedService cachedService() {
            return new CachedService();
        }
        @Bean
        @Primary
        public OpenBaoSessions fixtureSessions(VaultOperations vault, Clock clock) {
            var sessions = mock(OpenBaoSessions.class);
            when(sessions.clock()).thenReturn(clock);
            when(sessions.login()).thenAnswer(call ->
                    new OpenBaoSessions.Session(vault, clock.instant(), Duration.ofSeconds(600), false));
            when(sessions.login(any(Path.class))).thenAnswer(call ->
                    new OpenBaoSessions.Session(vault, clock.instant(), Duration.ofSeconds(600), false));
            return sessions;
        }
    }

    public static class CachedService {
        private final AtomicInteger calls = new AtomicInteger();

        @Cacheable("example")
        public int load(String key) { return this.calls.incrementAndGet(); }

        @CacheEvict("example")
        public void evict(String key) {}
    }

    @Test
    public void rejectsMissingIncompleteAndUnsafeResourceEntries() {
        var vault = mock(VaultOperations.class);
        var config = mock(VaultVersionedKeyValueOperations.class);
        when(vault.opsForVersionedKeyValue("kurumi-config")).thenReturn(config);
        var resources = new OpenBaoResources();
        assertThrows(IllegalStateException.class, () -> resources.get(vault));
        when(config.get("prod/resources")).thenReturn(Versioned.create(Map.of("POSTGRES_ROLE", "pg")));
        assertTrue(assertThrows(IllegalStateException.class, () -> resources.get(vault)).getMessage().contains("REDIS_ROLE"));
        when(config.get("prod/resources")).thenReturn(Versioned.create(Map.of(
                "POSTGRES_ROLE", "pg", "REDIS_ROLE", "cache", "TRANSIT_KEY", "../other")));
        assertTrue(assertThrows(IllegalStateException.class, () -> resources.get(vault)).getMessage().contains("TRANSIT_KEY"));
    }

    @Test
    public void onlyMissingKvUrlsUseLocalSettings() {
        var vault = mock(VaultOperations.class);
        var config = mock(VaultVersionedKeyValueOperations.class);
        when(vault.opsForVersionedKeyValue("kurumi-config")).thenReturn(config);
        var local = "postgresql://localhost/kurumi";
        assertEquals(local, OpenBaoResources.url(vault, "prod/postgres", "DB_URL", local));
        when(config.get("prod/redis")).thenReturn(Versioned.create(Map.of("other", "value")));
        assertEquals("redis://local", OpenBaoResources.url(vault, "prod/redis", "REDIS_URL", "redis://local"));
        when(config.get("prod/postgres")).thenReturn(Versioned.create(Map.of("DB_URL", " ")));
        assertThrows(IllegalStateException.class, () -> OpenBaoResources.url(vault, "prod/postgres", "DB_URL", local));
        when(config.get("prod/redis")).thenThrow(new IllegalStateException("denied"));
        assertThrows(IllegalStateException.class, () -> OpenBaoResources.url(vault, "prod/redis", "REDIS_URL", "redis://local"));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    public void productionClientsUseOpenBaoAndRefreshOnSchedule(@TempDir Path directory, CapturedOutput output) throws Exception {
        var vault = mock(VaultOperations.class);
        var lease = new VaultResponse();
        lease.setLeaseDuration(600);
        lease.setData(Map.of("username", "leased_user", "password", "pw"));
        when(vault.read("database/creds/custom-pg")).thenReturn(lease);
        var redisLease = new AtomicReference<>(RedisRotationTest.lease("kurumi-old", "old"));
        when(vault.read("database/creds/custom-cache")).thenAnswer(call -> redisLease.get());
        var time = new AtomicReference<>(Instant.now());
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(call -> time.get());

        // Exercise PEM trust-store setup without contacting an external service.
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init((java.security.KeyStore) null);
        var ca = ((X509TrustManager) trust.getTrustManagers()[0]).getAcceptedIssuers()[0];
        String pem = Base64.getMimeEncoder().encodeToString(ca.getEncoded());
        var caFile = Files.writeString(directory.resolve("ca.pem"), "-----BEGIN CERTIFICATE-----\n" + pem + "\n-----END CERTIFICATE-----\n");

        String endpointUrl = "h2:mem:" + UUID.randomUUID();
        String url = "jdbc:" + endpointUrl;
        var config = mock(VaultVersionedKeyValueOperations.class);
        when(vault.opsForVersionedKeyValue("kurumi-config")).thenReturn(config);
        when(config.get("prod/postgres")).thenReturn(Versioned.create(Map.of("DB_URL", endpointUrl)));
        when(config.get("prod/resources")).thenReturn(Versioned.create(Map.of(
                "POSTGRES_ROLE", "custom-pg", "REDIS_ROLE", "custom-cache", "TRANSIT_KEY", "custom-key")));
        try (var admin = DriverManager.getConnection(url, "sa", ""); var sql = admin.createStatement();
             var endpoint = new RedisRotationTest.RedisEndpoint()) {
            when(config.get("prod/redis")).thenReturn(Versioned.create(Map.of(
                    "REDIS_URL", "redis://127.0.0.1:" + endpoint.port())));
            sql.execute("create user leased_user password 'pw'");
            try (var context = new SpringApplicationBuilder(ProductionConnections.class, RedisConfiguration.class,
                    TokenSigning.class, SessionsFixture.class)
                    .web(WebApplicationType.NONE)
                    .properties("SPRING_DATA_REDIS_HOST=unused.invalid", "SPRING_DATA_REDIS_PORT=1")
                    .initializers(ctx -> {
                        ctx.getBeanFactory().registerSingleton("testVault", vault);
                        ctx.getBeanFactory().registerSingleton("testClock", clock);
                    })
                    .run("--spring.profiles.active=prod", "--DB_URL=postgresql://unused.invalid/kurumi",
                            "--REDIS_URL=redis://127.0.0.1:1",
                            "--OPENBAO_CA_RESOURCE=" + caFile.toUri(), "--OPENBAO_ROLE_ID=role",
                            "--DB_USERNAME=ignored", "--DB_PASSWORD=ignored", "--REDIS_USERNAME=ignored",
                            "--REDIS_PASSWORD=ignored",
                            "--kurumi.rotation.poll-interval=100ms")) {
                try (var connection = context.getBean(DataSource.class).getConnection()) {
                    assertEquals("LEASED_USER", connection.getMetaData().getUserName());
                }
                verifyTransitToken(context.getBean(TokenSigner.class), context.getBean(JwtDecoder.class), vault);
                var changes = output.getAll().lines().filter(line -> line.contains("Transit signing key version")).toList();
                assertEquals(1, changes.size());
                assertTrue(changes.getFirst().endsWith("Transit signing key version changed from 1 to 2"));
                assertFalse(output.getAll().contains("custom-key"));
                assertFalse(output.getAll().contains("こんにちは"));
                var service = context.getBean(CachedService.class);
                assertEquals(1, service.load("item"));
                assertTrue(endpoint.values.containsKey("kurumi::example::item"));
                redisLease.set(RedisRotationTest.lease("kurumi-new", "new"));
                time.updateAndGet(now -> now.plusSeconds(31));
                await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                    verify(vault).write("auth/token/revoke-self", Map.of());
                    assertEquals("kurumi-new", endpoint.lastAuthenticated.get());
                });
                assertEquals(1, service.load("item"));
                service.evict("item");
                assertEquals(2, service.load("item"));
                var metrics = context.getBean(SimpleMeterRegistry.class);
                assertEquals(1, metrics.get("kurumi.cache.operation").tag("result", "hit").timer().count());
                assertEquals(2, metrics.get("kurumi.cache.operation").tag("result", "miss").timer().count());
                assertFalse(output.getAll().contains("kurumi::example::item"));
                verify(config, times(1)).get("prod/resources");
                verify(config, times(2)).get("prod/redis");
            }
        }
    }

    private static void verifyTransitToken(TokenSigner signer, JwtDecoder decoder, VaultOperations vault) throws Exception {
        var generator = KeyPairGenerator.getInstance("ML-DSA-65");
        var first = generator.generateKeyPair();
        var second = generator.generateKeyPair();
        var factory = KeyFactory.getInstance("ML-DSA-65");
        var versions = Map.of("1", Map.of("public_key", Base64.getEncoder().encodeToString(
                        factory.getKeySpec(first.getPublic(), EncodedKeySpec.class).getEncoded())),
                "2", Map.of("public_key", Base64.getEncoder().encodeToString(
                        factory.getKeySpec(second.getPublic(), EncodedKeySpec.class).getEncoded())));
        var meta = new VaultResponse();
        meta.setData(Map.of("type", "mldsa-65", "latest_version", 1, "keys", Map.of("1", versions.get("1"))));
        when(vault.read("transit/keys/custom-key")).thenReturn(meta);
        when(vault.write(eq("transit/sign/custom-key"), anyMap())).thenAnswer(call -> {
            Map<String, Object> request = call.getArgument(1);
            int version = (int) request.get("key_version");
            assertTrue(version == 1 || version == 2);
            assertEquals(2, request.size());
            var signature = Signature.getInstance("ML-DSA-65");
            signature.initSign(version == 1 ? first.getPrivate() : second.getPrivate());
            signature.update(Base64.getDecoder().decode((String) request.get("input")));
            var response = new VaultResponse();
            response.setData(Map.of("signature", "vault:v" + version + ":" + Base64.getEncoder().encodeToString(signature.sign())));
            return response;
        });
        String data = "{\"iss\":\"other\",\"text\":\"こんにちは\"}";
        var jwt = SignedJWT.parse(signer.sign(data));
        assertEquals(data, decoder.decode(jwt.serialize()).getClaimAsString("data"));
        meta.setData(Map.of("type", "mldsa-65", "latest_version", 2, "keys", versions));
        var issued = await().atMost(Duration.ofSeconds(10)).until(() -> SignedJWT.parse(signer.sign(data)),
                token -> token.getHeader().getKeyID().equals("custom-key:v2"));
        assertEquals(data, decoder.decode(issued.serialize()).getClaimAsString("data"));
        var rotatedHeader = new com.nimbusds.jose.JWSHeader.Builder(jwt.getHeader()).keyID("custom-key:v2").build();
        String input = rotatedHeader.toBase64URL() + "." + jwt.getPayload().toBase64URL();
        assertThrows(JwtException.class, () -> decoder.decode(input + "." + jwt.getSignature()));
        var signature = Signature.getInstance("ML-DSA-65");
        signature.initSign(second.getPrivate());
        signature.update(input.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        String rotated = input + "." + Base64URL.encode(signature.sign());
        assertEquals(data, decoder.decode(rotated).getClaimAsString("data"));
        assertEquals(data, decoder.decode(jwt.serialize()).getClaimAsString("data"));
        assertEquals("custom-key:v1", jwt.getHeader().getKeyID());
        var claims = jwt.getJWTClaimsSet();
        assertEquals(data, claims.getStringClaim("data"));
        assertEquals("kurumi", claims.getIssuer());
        assertEquals(Duration.ofMinutes(5), Duration.between(claims.getIssueTime().toInstant(), claims.getExpirationTime().toInstant()));
        var wrongVersion = new VaultResponse();
        wrongVersion.setData(Map.of("signature", "vault:v1:AAAA"));
        doReturn(wrongVersion).when(vault).write(eq("transit/sign/custom-key"), anyMap());
        assertThrows(IllegalStateException.class, () -> signer.sign(data));
    }
}
