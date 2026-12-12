package dev.justapie.kurumi.infrastructure.common.openbao;

import com.zaxxer.hikari.HikariConfig;
import dev.justapie.kurumi.infrastructure.common.config.RedisConfiguration.RedisConnections;
import dev.justapie.kurumi.infrastructure.common.security.TokenSigning.SigningKey;
import dev.justapie.kurumi.infrastructure.common.security.TokenSigning.TokenKeys;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ResourceLoader;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.vault.client.ClientHttpRequestFactoryFactory;
import org.springframework.vault.client.RestTemplateBuilder;
import org.springframework.vault.client.VaultEndpoint;
import org.springframework.vault.support.ClientOptions;
import org.springframework.vault.support.SslConfiguration;

@Configuration(proxyBeanMethods = false)
@Profile("prod")
@EnableScheduling
class ProductionConnections {
    @Bean
    OpenBaoSessions openBaoSessions(ResourceLoader resources,
            @Value("${spring.cloud.vault.host}") String host, @Value("${spring.cloud.vault.port}") int port,
            @Value("${spring.cloud.vault.scheme}") String scheme,
            @Value("${spring.cloud.vault.ssl.trust-store}") String ca,
            @Value("${spring.cloud.vault.app-role.role-id}") String role,
            @Value("${kurumi.openbao.wrap-token-file}") Path wrapper,
            @Value("${OPENBAO_SECRET_ID_FILE:}") String secretFile) {
        if (!secretFile.isBlank() && "http".equals(scheme)
                && !Set.of("127.0.0.1", "localhost", "::1").contains(host)) {
            throw new IllegalArgumentException("Reusable AppRole SecretIDs require HTTPS outside loopback");
        }
        var ssl = switch (scheme) {
            case "http" -> SslConfiguration.unconfigured();
            case "https" -> {
                if (ca.isBlank()) throw new IllegalArgumentException("OPENBAO_CA_RESOURCE is required for HTTPS");
                var trust = SslConfiguration.KeyStoreConfiguration.of(resources.getResource(ca)).withStoreType("PEM");
                yield SslConfiguration.forTrustStore(trust);
            }
            default -> throw new IllegalArgumentException("OPENBAO_SCHEME must be http or https");
        };
        var endpoint = VaultEndpoint.create(host, port);
        endpoint.setScheme(scheme);
        var requestFactory = ClientHttpRequestFactoryFactory.create(new ClientOptions(), ssl);
        var client = RestTemplateBuilder.builder().endpoint(endpoint).requestFactory(requestFactory);
        return new OpenBaoSessions(client, role, wrapper, Clock.systemUTC(),
                secretFile.isBlank() ? null : Path.of(secretFile));
    }

    @Bean
    RotatingDataSource dataSource(OpenBaoSessions sessions, Environment environment,
            @Value("${spring.cloud.vault.database.role}") String role)
            throws SQLException {
        return new RotatingDataSource(sessions::login, vault -> {
            var entry = vault.opsForVersionedKeyValue("kurumi-config").get("prod/postgres");
            if (entry == null || !entry.hasData()) {
                throw new IllegalStateException("Missing OpenBao KV entry kurumi-config/prod/postgres");
            }
            var url = OpenBaoSessions.required(entry.getRequiredData(), "DB_URL");
            if (url.startsWith("jdbc:")) throw new IllegalStateException("OpenBao DB_URL must omit the jdbc: prefix");
            var config = new HikariConfig();
            Binder.get(environment).bind("spring.datasource.hikari", Bindable.ofInstance(config));
            config.setJdbcUrl("jdbc:" + url);
            return config;
        }, role, sessions.clock());
    }

    @Bean
    ThreadPoolTaskScheduler taskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("credential-refresh-");
        return scheduler;
    }

    @Bean
    TokenKeys transitSigningKey(RotatingDataSource database,
            @Value("${kurumi.token.transit-key:kurumi-jwt-mldsa}") String name) {
        if (!name.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException("Invalid Transit signing key name");
        var publicKeys = new TransitPublicKeys(name, database, Clock.systemUTC());
        return new TokenKeys(() -> {
            int version = publicKeys.latestSigningVersion();
            return new SigningKey(name + ":v" + version, new TransitSigner(database, name, version));
        }, publicKeys::find);
    }

    @Bean
    RotatingRedisConnectionFactory redisConnectionFactory(OpenBaoSessions sessions, RedisConnections redis,
            @Value("${kurumi.openbao.redis-role}") String role,
            @Value("${kurumi.openbao.redis-wrap-token-file}") Path wrapper) {
        return new RotatingRedisConnectionFactory(() -> sessions.login(wrapper),
                credentials -> redis.factory(credentials.getUser(), credentials.getPassword()), role, sessions.clock());
    }
}
