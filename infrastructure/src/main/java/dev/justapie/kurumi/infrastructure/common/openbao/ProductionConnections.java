package dev.justapie.kurumi.infrastructure.common.openbao;

import com.zaxxer.hikari.HikariConfig;
import dev.justapie.kurumi.infrastructure.common.config.RedisConfiguration.RedisConnections;
import dev.justapie.kurumi.infrastructure.common.security.SigningKey;
import dev.justapie.kurumi.infrastructure.common.security.TokenSigning.TokenKeys;
import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Set;
import org.apache.hc.client5.http.impl.DefaultHttpRequestRetryStrategy;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ResourceLoader;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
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
public class ProductionConnections {
    @Bean
    public OpenBaoResources openBaoResources() {
        return new OpenBaoResources();
    }

    @Bean
    public OpenBaoSessions openBaoSessions(ResourceLoader resources,
            @Value("${spring.cloud.vault.host}") String host, @Value("${spring.cloud.vault.port}") int port,
            @Value("${spring.cloud.vault.scheme}") String scheme,
            @Value("${spring.cloud.vault.ssl.trust-store}") String ca,
            @Value("${spring.cloud.vault.app-role.role-id}") String role,
            @Value("${kurumi.openbao.wrap-token-file}") Path wrapper,
            @Value("${OPENBAO_SECRET_ID_FILE:}") String secretFile) throws IOException, GeneralSecurityException {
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
        // HttpClient otherwise repeats even POSTs on 429/503 before the shared login backoff sees them.
        var http = ClientHttpRequestFactoryFactory.HttpComponents.getHttpClientBuilder(new ClientOptions(), ssl)
                .setRetryStrategy(new DefaultHttpRequestRetryStrategy() {
                    @Override
                    public boolean retryRequest(HttpResponse response, int count, HttpContext context) {
                        var request = HttpClientContext.cast(context).getRequest();
                        return !"/v1/auth/approle/login".equals(request.getPath())
                                && super.retryRequest(response, count, context);
                    }
                }).build();
        var requestFactory = new HttpComponentsClientHttpRequestFactory(http);
        var client = RestTemplateBuilder.builder().endpoint(endpoint).requestFactory(requestFactory);
        return new OpenBaoSessions(client, role, wrapper, Clock.systemUTC(),
                secretFile.isBlank() ? null : Path.of(secretFile));
    }

    @Bean
    public RotatingDataSource dataSource(OpenBaoSessions sessions, Environment environment,
            OpenBaoResources resources) throws SQLException {
        return new RotatingDataSource(sessions::login, vault -> {
            var url = OpenBaoResources.url(vault, "prod/postgres", "DB_URL", environment.getProperty("DB_URL", ""));
            if (url.isBlank()) throw new IllegalStateException("Set DB_URL in kurumi-config/prod/postgres or the environment");
            if (url.startsWith("jdbc:")) throw new IllegalStateException("DB_URL must omit the jdbc: prefix");
            var config = new HikariConfig();
            Binder.get(environment).bind("spring.datasource.hikari", Bindable.ofInstance(config));
            config.setJdbcUrl("jdbc:" + url);
            return config;
        }, vault -> resources.get(vault).postgresRole(), sessions.clock());
    }

    @Bean
    public SecretIdRotation secretIdRotation(RotatingDataSource database, OpenBaoSessions sessions) {
        return new SecretIdRotation(database, sessions);
    }

    @Bean
    public ThreadPoolTaskScheduler taskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(3);
        scheduler.setThreadNamePrefix("credential-refresh-");
        return scheduler;
    }

    @Bean
    public TokenKeys transitSigningKey(RotatingDataSource database, OpenBaoResources resources) {
        var name = database.withVault(resources::get).transitKey();
        var publicKeys = new TransitPublicKeys(name, database, Clock.systemUTC());
        return new TokenKeys(() -> {
            int version = publicKeys.latestSigningVersion();
            return new SigningKey(name + ":v" + version, new TransitSigner(database, name, version));
        }, publicKeys::find);
    }

    @Bean
    public RotatingRedisConnectionFactory redisConnectionFactory(OpenBaoSessions sessions, RedisConnections redis,
            OpenBaoResources resources,
            @Value("${REDIS_URL:}") String fallbackUrl,
            @Value("${kurumi.openbao.redis-wrap-token-file}") Path wrapper) {
        return new RotatingRedisConnectionFactory(() -> sessions.login(wrapper),
                (vault, credentials) -> redis.withUrl(OpenBaoResources.url(vault, "prod/redis", "REDIS_URL", fallbackUrl))
                        .factory(credentials.getUser(), credentials.getPassword()),
                vault -> resources.get(vault).redisRole(), sessions.clock());
    }
}
