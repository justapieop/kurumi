package dev.justapie.kurumi.infrastructure.common.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.cache.BatchStrategies;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.jedis.JedisClientConfiguration;
import org.springframework.data.redis.connection.jedis.JedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.util.StringUtils;

@Configuration(proxyBeanMethods = false)
@Profile("prod | dev | test")
@EnableCaching
public class RedisConfiguration {
    @Bean
    public RedisConnections redisConnections(@Value("${spring.data.redis.host:localhost}") String host,
            @Value("${spring.data.redis.port:6379}") int port, @Value("${spring.data.redis.database:0}") int db,
            @Value("${spring.data.redis.ssl.enabled:false}") boolean tls,
            @Value("${spring.data.redis.timeout:5s}") Duration timeout) {
        return new RedisConnections(host, port, db, tls, timeout);
    }

    public record RedisConnections(String host, int port, int db, boolean tls, Duration timeout) {
        public RedisConnections withUrl(String url) {
            if (url.isEmpty()) return this;
            var endpoint = RedisEndpoint.parse(url);
            return new RedisConnections(endpoint.host(), endpoint.port(),
                    endpoint.database() == null ? this.db : endpoint.database(), endpoint.tls(), this.timeout);
        }

        public JedisConnectionFactory factory(String username, char[] password) {
            var server = new RedisStandaloneConfiguration(this.host, this.port);
            server.setDatabase(this.db);
            server.setUsername(StringUtils.hasText(username) ? username : null);
            server.setPassword(RedisPassword.of(password));
            var client = JedisClientConfiguration.builder().connectTimeout(this.timeout).readTimeout(this.timeout);
            if (this.tls) client.useSsl();
            return new JedisConnectionFactory(server, client.build());
        }
    }

    @Bean
    @Profile("(dev | test) & !prod")
    public JedisConnectionFactory localRedisConnectionFactory(RedisConnections redis,
            @Value("${REDIS_URL:}") String url,
            @Value("${spring.data.redis.username:}") String username,
            @Value("${spring.data.redis.password:}") String password) {
        return redis.withUrl(url).factory(username, password.toCharArray());
    }

    @Bean
    public StringRedisTemplate stringRedisTemplate(RedisConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }

    @Bean
    public RedisCacheManager cacheManager(RedisConnectionFactory factory, ObjectProvider<MeterRegistry> registries,
            @Value("${spring.cache.redis.time-to-live:10m}") Duration ttl) {
        var writer = RedisCacheWriter.nonLockingRedisCacheWriter(factory, BatchStrategies.scan(512));
        var defaults = RedisCacheConfiguration.defaultCacheConfig().prefixCacheNameWith("kurumi::").entryTtl(ttl);
        var metrics = new RedisCacheMetrics(registries.getIfAvailable(() -> Metrics.globalRegistry));
        return RedisCacheManager.builder(metrics.observe(writer)).cacheDefaults(defaults).build();
    }
}
