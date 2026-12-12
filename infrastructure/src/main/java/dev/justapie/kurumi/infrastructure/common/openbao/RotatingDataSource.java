package dev.justapie.kurumi.infrastructure.common.openbao;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.function.Function;
import org.springframework.vault.core.VaultOperations;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.scheduling.annotation.Scheduled;

final class RotatingDataSource extends AbstractDataSource implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(RotatingDataSource.class);
    private final Object routing = new Object();
    private final List<Generation> retired = new ArrayList<>();
    private final Supplier<OpenBaoSessions.Session> login;
    private final Function<VaultOperations, HikariConfig> poolConfig;
    private final Function<VaultOperations, String> role;
    private final Clock clock;
    private volatile Generation current;

    private static final class Generation {
        final HikariDataSource pool;
        final OpenBaoSessions.Session session;
        final Instant rotateAt;
        int activeAcquisitions;

        Generation(HikariDataSource pool, OpenBaoSessions.Session session, Instant rotateAt) {
            this.pool = pool;
            this.session = session;
            this.rotateAt = rotateAt;
        }
    }

    RotatingDataSource(Supplier<OpenBaoSessions.Session> login, Function<VaultOperations, HikariConfig> poolConfig,
                       Function<VaultOperations, String> role, Clock clock) throws SQLException {
        this.login = login;
        this.poolConfig = poolConfig;
        this.role = role;
        this.clock = clock;
        this.current = prepare();
    }

    <T> T withVault(Function<VaultOperations, T> operation) {
        Generation selected = acquire();
        if (selected == null) throw new IllegalStateException("OpenBao session closed");
        try {
            return operation.apply(selected.session.vault());
        } finally {
            release(selected);
        }
    }

    private Generation acquire() {
        synchronized (routing) {
            if (current != null) current.activeAcquisitions++;
            return current;
        }
    }

    private void release(Generation selected) {
        synchronized (routing) {
            selected.activeAcquisitions--;
        }
    }

    private Generation prepare() throws SQLException {
        var session = login.get();
        HikariDataSource pool = null;
        try {
            var path = "database/creds/" + role.apply(session.vault());
            var config = poolConfig.apply(session.vault());
            var issued = clock.instant();
            var secret = Objects.requireNonNull(session.vault().read(path), "Missing database lease");
            config.setUsername(OpenBaoSessions.required(secret.getRequiredData(), "username"));
            config.setPassword(OpenBaoSessions.required(secret.getRequiredData(), "password"));
            pool = new HikariDataSource(config);
            try (var connection = pool.getConnection()) {
                if (!connection.isValid(5)) throw new SQLException("Replacement database connection failed validation");
            }
            var leaseEnd = issued.plusSeconds(secret.getLeaseDuration());
            var rotateAt = issued.plus(Duration.between(issued, leaseEnd).dividedBy(2));
            if (!rotateAt.isAfter(clock.instant()) || !session.expires().isAfter(clock.instant())) throw new SQLException("Insufficient database lease lifetime");
            return new Generation(pool, session, rotateAt);
        } catch (RuntimeException | SQLException failure) {
            if (pool != null) pool.close();
            revoke(session);
            throw failure;
        }
    }

    @Override
    public Connection getConnection() throws SQLException {
        Generation selected = acquire();
        if (selected == null) throw new SQLException("Datasource closed");
        try {
            return selected.pool.getConnection();
        } finally {
            release(selected);
        }
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        throw new java.sql.SQLFeatureNotSupportedException("Production JDBC connections use OpenBao");
    }

    @Scheduled(fixedDelayString = "${kurumi.rotation.poll-interval:5s}")
    synchronized void refresh() {
        if (current == null) return;
        try {
            if (current.session.needsReplacement(clock.instant()) || !clock.instant().isBefore(current.rotateAt)) {
                var replacement = prepare();
                synchronized (routing) {
                    retired.add(current);
                    current = replacement;
                }
                LOG.info("Switched to a verified PostgreSQL credential");
            }
        } catch (SQLException | RuntimeException ex) {
            LOG.warn("PostgreSQL credential refresh failed ({}), retaining current pool", ex.getClass().getSimpleName());
        }
        retired.removeIf(generation -> {
            synchronized (routing) {
                if (generation.activeAcquisitions != 0 || generation.pool.getHikariPoolMXBean().getActiveConnections() != 0)
                    return false;
            }
            dispose(generation);
            return true;
        });
    }

    private static void revoke(OpenBaoSessions.Session session) {
        try {
            session.revoke();
        } catch (RuntimeException ex) {
            LOG.warn("Could not revoke retired OpenBao session, its TTL still applies");
        }
    }

    private static void dispose(Generation generation) {
        generation.pool.close();
        revoke(generation.session);
    }

    @Override
    public synchronized void close() {
        synchronized (routing) {
            if (current == null) return;
            retired.add(current);
            current = null;
        }
        retired.forEach(RotatingDataSource::dispose);
        retired.clear();
    }
}
