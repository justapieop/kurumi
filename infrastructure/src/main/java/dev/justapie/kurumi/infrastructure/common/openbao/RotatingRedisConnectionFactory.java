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

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aopalliance.intercept.MethodInterceptor;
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

@Slf4j
public final class RotatingRedisConnectionFactory implements RedisConnectionFactory, AutoCloseable {
    private static final PassThroughExceptionTranslationStrategy EXCEPTIONS =
            new PassThroughExceptionTranslationStrategy(new JedisExceptionConverter());

    private final Object routing = new Object();
    private final List<Generation> retired = new ArrayList<>();
    private final Supplier<OpenBaoSessions.Session> login;
    private final BiFunction<VaultOperations, RedisCredentials, JedisConnectionFactory> factory;
    private final Function<VaultOperations, String> role;
    private final Clock clock;
    private Generation current;
    private long generationNumber;

    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    private static final class Generation {
        private final String name;
        private final JedisConnectionFactory factory;
        private final OpenBaoSessions.Session session;
        private final Instant rotateAt;
        private int borrowers;
    }

    public RotatingRedisConnectionFactory(Supplier<OpenBaoSessions.Session> login,
            BiFunction<VaultOperations, RedisCredentials, JedisConnectionFactory> factory,
            Function<VaultOperations, String> role, Clock clock) {
        this.login = login;
        this.factory = factory;
        this.role = role;
        this.clock = clock;
        this.current = this.prepare();
        log.info("Redis client {} is active. Lease rotation due at {}", this.current.name, this.current.rotateAt);
    }

    private Generation prepare() {
        var session = this.login.get();
        JedisConnectionFactory candidate = null;
        try {
            var path = "database/creds/" + this.role.apply(session.vault());
            var issued = this.clock.instant();
            var secret = session.vault().read(path);
            if (secret == null || secret.getLeaseDuration() <= 0 || secret.getLeaseId() == null
                    || secret.getLeaseId().isBlank()) {
                throw new IllegalStateException("OpenBao did not return a Redis credential lease");
            }
            var data = secret.getRequiredData();
            candidate = this.factory.apply(session.vault(), new DefaultRedisCredentials(OpenBaoSessions.required(data, "username"),
                    OpenBaoSessions.required(data, "password").toCharArray()));
            candidate.afterPropertiesSet();
            try (var connection = candidate.getConnection()) {
                if (!"PONG".equals(connection.ping())) throw new IllegalStateException("Redis PING failed");
            }
            var leaseEnd = issued.plusSeconds(secret.getLeaseDuration());
            var rotateAt = issued.plus(Duration.between(issued, leaseEnd).dividedBy(2));
            if (!rotateAt.isAfter(this.clock.instant()) || !session.expires().isAfter(this.clock.instant())) throw new IllegalStateException("Insufficient Redis lease lifetime");
            this.generationNumber++;
            return new Generation("Jedis-" + this.generationNumber, candidate, session, rotateAt);
        } catch (RuntimeException failure) {
            dispose(candidate, session);
            throw failure;
        }
    }

    @Override
    public RedisConnection getConnection() {
        Generation selected;
        synchronized (this.routing) {
            selected = this.current;
            if (selected == null) throw new IllegalStateException("Redis connection factory closed");
            selected.borrowers++;
        }
        try {
            return this.trackClose(selected.factory.getConnection(), selected);
        } catch (RuntimeException failure) {
            this.release(selected);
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
                    this.release(selected);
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
        synchronized (this.routing) {
            generation.borrowers--;
        }
    }

    @Scheduled(fixedDelayString = "${kurumi.rotation.poll-interval:5s}")
    public synchronized void refresh() {
        if (this.current == null) return;
        boolean replaceSession = this.current.session.needsReplacement(this.clock.instant());
        if (replaceSession || !this.clock.instant().isBefore(this.current.rotateAt)) {
            var previous = this.current;
            try {
                log.debug("Preparing Redis replacement for {}", previous.name);
                var replacement = this.prepare();
                synchronized (this.routing) {
                    this.retired.add(previous);
                    this.current = replacement;
                }
                log.info("Redis credentials rotated ({}). New connections use {}. Retiring {} after current work finishes",
                        replaceSession ? "OpenBao session replacement" : "lease midpoint", replacement.name, previous.name);
                log.debug("Redis client {} lease rotation due at {}", replacement.name, replacement.rotateAt);
            } catch (OpenBaoSessions.LoginDeferredException deferred) {
                log.debug("Redis client {} retained while AppRole login is deferred", previous.name);
            } catch (RuntimeException failure) {
                log.warn("Redis credential rotation failed ({}). Client {} remains active",
                        failure.getClass().getSimpleName(), previous.name);
            }
        }
        this.retired.removeIf(generation -> {
            synchronized (this.routing) {
                if (generation.borrowers != 0) return false;
            }
            log.info("Closing retired Redis client {} after credential rotation. All connections returned", generation.name);
            dispose(generation.factory, generation.session);
            return true;
        });
    }

    private static void dispose(JedisConnectionFactory factory, OpenBaoSessions.Session session) {
        try {
            if (factory != null) factory.destroy();
        } catch (RuntimeException failure) {
            log.warn("Could not close Redis client ({})", failure.getClass().getSimpleName());
        }
        try {
            session.revoke();
        } catch (RuntimeException failure) {
            log.warn("Could not revoke Redis OpenBao session, its TTL still applies");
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
        synchronized (this.routing) {
            if (this.current == null) return;
            this.retired.add(this.current);
            this.current = null;
        }
        this.retired.forEach(generation -> {
            log.info("Closing Redis client {} during connection factory shutdown", generation.name);
            dispose(generation.factory, generation.session);
        });
        this.retired.clear();
    }
}
