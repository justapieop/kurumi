package dev.justapie.kurumi.infrastructure.common.openbao;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.aopalliance.intercept.MethodInterceptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.InvalidDataAccessResourceUsageException;
import org.springframework.data.redis.PassThroughExceptionTranslationStrategy;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisSentinelConnection;
import org.springframework.data.redis.connection.jedis.JedisConnectionFactory;
import org.springframework.data.redis.connection.jedis.JedisExceptionConverter;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.vault.core.VaultOperations;
import redis.clients.jedis.DefaultRedisCredentials;
import redis.clients.jedis.RedisCredentials;

final class RotatingRedisConnectionFactory implements RedisConnectionFactory, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(RotatingRedisConnectionFactory.class);
    private static final PassThroughExceptionTranslationStrategy EXCEPTIONS =
            new PassThroughExceptionTranslationStrategy(new JedisExceptionConverter());

    private final Object routing = new Object();
    private final List<Generation> retired = new ArrayList<>();
    private final Supplier<OpenBaoSessions.Session> login;
    private final BiFunction<VaultOperations, RedisCredentials, JedisConnectionFactory> factory;
    private final Function<VaultOperations, String> role;
    private final Clock clock;
    private Generation current;

    private static final class Generation {
        final JedisConnectionFactory factory;
        final OpenBaoSessions.Session session;
        final Instant rotateAt;
        int borrowers;

        Generation(JedisConnectionFactory factory, OpenBaoSessions.Session session, Instant rotateAt) {
            this.factory = factory;
            this.session = session;
            this.rotateAt = rotateAt;
        }
    }

    RotatingRedisConnectionFactory(Supplier<OpenBaoSessions.Session> login,
            BiFunction<VaultOperations, RedisCredentials, JedisConnectionFactory> factory,
            Function<VaultOperations, String> role, Clock clock) {
        this.login = login;
        this.factory = factory;
        this.role = role;
        this.clock = clock;
        this.current = prepare();
    }

    private Generation prepare() {
        var session = login.get();
        JedisConnectionFactory candidate = null;
        try {
            var path = "database/creds/" + role.apply(session.vault());
            var issued = clock.instant();
            var secret = session.vault().read(path);
            if (secret == null || secret.getLeaseDuration() <= 0 || secret.getLeaseId() == null
                    || secret.getLeaseId().isBlank()) {
                throw new IllegalStateException("OpenBao did not return a Redis credential lease");
            }
            var data = secret.getRequiredData();
            candidate = factory.apply(session.vault(), new DefaultRedisCredentials(OpenBaoSessions.required(data, "username"),
                    OpenBaoSessions.required(data, "password").toCharArray()));
            candidate.afterPropertiesSet();
            try (var connection = candidate.getConnection()) {
                if (!"PONG".equals(connection.ping())) throw new IllegalStateException("Redis PING failed");
            }
            var leaseEnd = issued.plusSeconds(secret.getLeaseDuration());
            var rotateAt = issued.plus(Duration.between(issued, leaseEnd).dividedBy(2));
            if (!rotateAt.isAfter(clock.instant()) || !session.expires().isAfter(clock.instant())) throw new IllegalStateException("Insufficient Redis lease lifetime");
            return new Generation(candidate, session, rotateAt);
        } catch (RuntimeException failure) {
            dispose(candidate, session);
            throw failure;
        }
    }

    @Override
    public RedisConnection getConnection() {
        Generation selected;
        synchronized (routing) {
            selected = current;
            if (selected == null) throw new IllegalStateException("Redis connection factory closed");
            selected.borrowers++;
        }
        try {
            return trackClose(selected.factory.getConnection(), selected);
        } catch (RuntimeException failure) {
            release(selected);
            throw failure;
        }
    }

    private RedisConnection trackClose(RedisConnection delegate, Generation selected) {
        var closed = new AtomicBoolean();
        var proxy = new ProxyFactory();
        proxy.setTarget(delegate);
        proxy.setInterfaces(RedisConnection.class);
        proxy.setOpaque(true);
        proxy.addAdvice((MethodInterceptor) invocation -> {
            if (!invocation.getMethod().getName().equals("close")) return invocation.proceed();
            if (closed.compareAndSet(false, true)) {
                try {
                    delegate.close();
                } finally {
                    release(selected);
                }
            }
            return null;
        });
        try {
            return (RedisConnection) proxy.getProxy(RedisConnection.class.getClassLoader());
        } catch (RuntimeException failure) {
            delegate.close();
            throw failure;
        }
    }

    private void release(Generation generation) {
        synchronized (routing) {
            generation.borrowers--;
        }
    }

    @Scheduled(fixedDelayString = "${kurumi.rotation.poll-interval:5s}")
    synchronized void refresh() {
        if (current == null) return;
        if (current.session.needsReplacement(clock.instant()) || !clock.instant().isBefore(current.rotateAt)) {
            try {
                var replacement = prepare();
                synchronized (routing) {
                    retired.add(current);
                    current = replacement;
                }
                LOG.info("Switched to a verified Redis credential");
            } catch (RuntimeException failure) {
                LOG.warn("Redis credential refresh failed ({}), retaining current pool", failure.getClass().getSimpleName());
            }
        }
        retired.removeIf(generation -> {
            synchronized (routing) {
                if (generation.borrowers != 0) return false;
            }
            dispose(generation.factory, generation.session);
            return true;
        });
    }

    private static void dispose(JedisConnectionFactory factory, OpenBaoSessions.Session session) {
        try {
            if (factory != null) factory.destroy();
        } catch (RuntimeException failure) {
            LOG.warn("Could not close retired Jedis pool ({})", failure.getClass().getSimpleName());
        }
        try {
            session.revoke();
        } catch (RuntimeException failure) {
            LOG.warn("Could not revoke Redis OpenBao session, its TTL still applies");
        }
    }

    @Override
    public boolean getConvertPipelineAndTxResults() {
        return true;
    }

    @Override
    public DataAccessException translateExceptionIfPossible(RuntimeException failure) {
        return EXCEPTIONS.translate(failure);
    }

    @Override
    public RedisClusterConnection getClusterConnection() {
        throw new InvalidDataAccessResourceUsageException("Redis Cluster is unavailable in standalone mode");
    }

    @Override
    public RedisSentinelConnection getSentinelConnection() {
        throw new InvalidDataAccessResourceUsageException("Redis Sentinel is unavailable in standalone mode");
    }

    @Override
    public synchronized void close() {
        synchronized (routing) {
            if (current == null) return;
            retired.add(current);
            current = null;
        }
        retired.forEach(generation -> dispose(generation.factory, generation.session));
        retired.clear();
    }
}
