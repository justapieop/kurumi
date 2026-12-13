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

import lombok.extern.slf4j.Slf4j;
import org.springframework.vault.core.VaultOperations;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.scheduling.annotation.Scheduled;

@Slf4j
public final class RotatingDataSource extends AbstractDataSource implements AutoCloseable {
    private final Object routing = new Object();
    private final List<Generation> retired = new ArrayList<>();
    private final Supplier<OpenBaoSessions.Session> login;
    private final Function<VaultOperations, HikariConfig> poolConfig;
    private final Function<VaultOperations, String> role;
    private final Clock clock;
    private volatile Generation current;

    private static final class Generation {
        private final HikariDataSource pool;
        private final OpenBaoSessions.Session session;
        private final Instant rotateAt;
        private int activeAcquisitions;

        private Generation(HikariDataSource pool, OpenBaoSessions.Session session, Instant rotateAt) {
            this.pool = pool;
            this.session = session;
            this.rotateAt = rotateAt;
        }
    }

    public RotatingDataSource(Supplier<OpenBaoSessions.Session> login, Function<VaultOperations, HikariConfig> poolConfig,
                       Function<VaultOperations, String> role, Clock clock) throws SQLException {
        this.login = login;
        this.poolConfig = poolConfig;
        this.role = role;
        this.clock = clock;
        this.current = prepare();
    }

    protected <T> T withVault(Function<VaultOperations, T> operation) {
        return withSession(session -> operation.apply(session.vault()));
    }

    <T> T withSession(Function<OpenBaoSessions.Session, T> operation) {
        Generation selected = acquire();
        if (selected == null) throw new IllegalStateException("OpenBao session closed");
        try {
            return operation.apply(selected.session);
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
    public synchronized void refresh() {
        if (current == null) return;
        try {
            if (current.session.needsReplacement(clock.instant()) || !clock.instant().isBefore(current.rotateAt)) {
                var replacement = prepare();
                synchronized (routing) {
                    retired.add(current);
                    current = replacement;
                }
                log.info("Switched to a verified PostgreSQL credential");
            }
        } catch (OpenBaoSessions.LoginDeferredException deferred) {
            log.debug("PostgreSQL pool retained while AppRole login is deferred");
        } catch (SQLException | RuntimeException ex) {
            log.warn("PostgreSQL credential refresh failed ({}), retaining current pool", ex.getClass().getSimpleName());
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
            log.warn("Could not revoke retired OpenBao session, its TTL still applies");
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
