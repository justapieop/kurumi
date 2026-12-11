package dev.justapie.kurumi.bootstrap.rotation;

import com.zaxxer.hikari.HikariConfig;
import dev.justapie.kurumi.bootstrap.TokenSigning.SigningKey;
import dev.justapie.kurumi.bootstrap.TokenSigning.TokenKeys;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.data.redis.cache.BatchStrategies;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.jedis.JedisClientConfiguration;
import org.springframework.data.redis.connection.jedis.JedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import redis.clients.jedis.RedisCredentials;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.function.Supplier;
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
@EnableCaching
class ProductionConnections {
    @Bean
    OpenBaoSessions openBaoSessions(ResourceLoader resources,
            @Value("${spring.cloud.vault.host}") String host, @Value("${spring.cloud.vault.port}") int port,
            @Value("${spring.cloud.vault.scheme}") String scheme,
            @Value("${spring.cloud.vault.ssl.trust-store}") String ca,
            @Value("${spring.cloud.vault.app-role.role-id}") String role,
            @Value("${kurumi.openbao.wrap-token-file}") Path wrapper) {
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
        return new OpenBaoSessions(RestTemplateBuilder.builder().endpoint(endpoint).requestFactory(requestFactory),
                role, wrapper, Clock.systemUTC());
    }

    @Bean
    RotatingDataSource dataSource(OpenBaoSessions sessions, Environment environment,
            @Value("${spring.datasource.url}") String url, @Value("${spring.cloud.vault.database.role}") String role)
            throws SQLException {
        return new RotatingDataSource(sessions::login, () -> {
            var config = new HikariConfig();
            Binder.get(environment).bind("spring.datasource.hikari", Bindable.ofInstance(config));
            config.setJdbcUrl(url);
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
    RedisConnections redisConnections(@Value("${spring.data.redis.host:localhost}") String host,
            @Value("${spring.data.redis.port:6379}") int port, @Value("${spring.data.redis.database:0}") int db,
            @Value("${spring.data.redis.ssl.enabled:false}") boolean tls,
            @Value("${spring.data.redis.timeout:5s}") Duration timeout) {
        return new RedisConnections(host, port, db, tls, timeout);
    }

    record RedisConnections(String host, int port, int db, boolean tls, Duration timeout) {
        JedisConnectionFactory factory(Supplier<RedisCredentials> credentials) {
            var server = new RedisStandaloneConfiguration(host, port);
            server.setDatabase(db);
            var client = JedisClientConfiguration.builder().connectTimeout(timeout).readTimeout(timeout)
                    .customizeClientConfig(config -> config.credentialsProvider(credentials));
            if (tls) client.useSsl();
            return new JedisConnectionFactory(server, client.build());
        }

        void probe(RedisCredentials candidate) {
            var probe = factory(() -> candidate);
            try {
                probe.afterPropertiesSet();
                try (var connection = probe.getConnection()) {
                    if (!"PONG".equals(connection.ping())) throw new IllegalStateException("Redis PING failed");
                }
            } finally {
                probe.destroy();
            }
        }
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
    RotatingRedisCredentials redisCredentials(RotatingDataSource database, RedisConnections redis,
            @Value("${OPENBAO_ENVIRONMENT}") String environment) {
        return new RotatingRedisCredentials(() -> database.session().vault(), environment, redis::probe);
    }

    @Bean
    JedisConnectionFactory redisConnectionFactory(RotatingRedisCredentials credentials, RedisConnections redis) {
        return redis.factory(credentials::current);
    }

    @Bean
    StringRedisTemplate stringRedisTemplate(JedisConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }

    @Bean
    RedisCacheManager cacheManager(JedisConnectionFactory factory,
            @Value("${spring.cache.redis.time-to-live:10m}") Duration ttl) {
        var writer = RedisCacheWriter.nonLockingRedisCacheWriter(factory, BatchStrategies.scan(512));
        var defaults = RedisCacheConfiguration.defaultCacheConfig().prefixCacheNameWith("kurumi::").entryTtl(ttl);
        return RedisCacheManager.builder(writer).cacheDefaults(defaults).build();
    }
}
