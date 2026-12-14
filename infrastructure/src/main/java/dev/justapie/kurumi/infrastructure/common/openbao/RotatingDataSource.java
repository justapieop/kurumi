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

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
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
    private long generationNumber;

    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    private static final class Generation {
        private final String name;
        private final HikariDataSource pool;
        private final OpenBaoSessions.Session session;
        private final Instant rotateAt;
        private int activeAcquisitions;
    }

    public RotatingDataSource(Supplier<OpenBaoSessions.Session> login, Function<VaultOperations, HikariConfig> poolConfig,
                       Function<VaultOperations, String> role, Clock clock) throws SQLException {
        this.login = login;
        this.poolConfig = poolConfig;
        this.role = role;
        this.clock = clock;
        this.current = this.prepare();
        log.info("PostgreSQL pool {} is active. Lease rotation due at {}", this.current.name, this.current.rotateAt);
    }

    protected <T> T withVault(Function<VaultOperations, T> operation) {
        return this.withSession(session -> operation.apply(session.vault()));
    }

    <T> T withSession(Function<OpenBaoSessions.Session, T> operation) {
        Generation selected = this.acquire();
        if (selected == null) throw new IllegalStateException("OpenBao session closed");
        try {
            return operation.apply(selected.session);
        } finally {
            this.release(selected);
        }
    }

    private Generation acquire() {
        synchronized (this.routing) {
            if (this.current != null) this.current.activeAcquisitions++;
            return this.current;
        }
    }

    private void release(Generation selected) {
        synchronized (this.routing) {
            selected.activeAcquisitions--;
        }
    }

    private Generation prepare() throws SQLException {
        var session = this.login.get();
        HikariDataSource pool = null;
        try {
            var path = "database/creds/" + this.role.apply(session.vault());
            var config = this.poolConfig.apply(session.vault());
            var issued = this.clock.instant();
            var secret = Objects.requireNonNull(session.vault().read(path), "Missing database lease");
            config.setUsername(OpenBaoSessions.required(secret.getRequiredData(), "username"));
            config.setPassword(OpenBaoSessions.required(secret.getRequiredData(), "password"));
            boolean customName = config.getPoolName() != null;
            pool = new HikariDataSource(config);
            try (var connection = pool.getConnection()) {
                if (!connection.isValid(5)) throw new SQLException("Replacement database connection failed validation");
            }
            var leaseEnd = issued.plusSeconds(secret.getLeaseDuration());
            var rotateAt = issued.plus(Duration.between(issued, leaseEnd).dividedBy(2));
            if (!rotateAt.isAfter(this.clock.instant()) || !session.expires().isAfter(this.clock.instant())) throw new SQLException("Insufficient database lease lifetime");
            // Hikari generates unique default names, but a configured name can repeat across rotations.
            this.generationNumber++;
            var name = customName ? pool.getPoolName() + "#" + this.generationNumber : pool.getPoolName();
            return new Generation(name, pool, session, rotateAt);
        } catch (RuntimeException | SQLException failure) {
            if (pool != null) {
                log.warn("Discarding unverified PostgreSQL pool {}", pool.getPoolName());
                pool.close();
            }
            revoke(session);
            throw failure;
        }
    }

    @Override
    public Connection getConnection() throws SQLException {
        Generation selected = this.acquire();
        if (selected == null) throw new SQLException("Datasource closed");
        try {
            return selected.pool.getConnection();
        } finally {
            this.release(selected);
        }
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        throw new java.sql.SQLFeatureNotSupportedException("Production JDBC connections use OpenBao");
    }

    @Scheduled(fixedDelayString = "${kurumi.rotation.poll-interval:5s}")
    public synchronized void refresh() {
        if (this.current == null) return;
        try {
            boolean replaceSession = this.current.session.needsReplacement(this.clock.instant());
            if (replaceSession || !this.clock.instant().isBefore(this.current.rotateAt)) {
                var previous = this.current;
                log.debug("Preparing PostgreSQL replacement for {}", previous.name);
                var replacement = this.prepare();
                synchronized (this.routing) {
                    this.retired.add(previous);
                    this.current = replacement;
                }
                log.info("PostgreSQL credentials rotated ({}). New connections use {}. Retiring {} after current work finishes",
                        replaceSession ? "OpenBao session replacement" : "lease midpoint",
                        replacement.name, previous.name);
                log.debug("PostgreSQL pool {} lease rotation due at {}", replacement.name, replacement.rotateAt);
            }
        } catch (OpenBaoSessions.LoginDeferredException deferred) {
            log.debug("PostgreSQL pool {} retained while AppRole login is deferred", this.current.name);
        } catch (SQLException | RuntimeException ex) {
            log.warn("PostgreSQL credential rotation failed ({}). Pool {} remains active",
                    ex.getClass().getSimpleName(), this.current.name);
        }
        this.retired.removeIf(generation -> {
            synchronized (this.routing) {
                if (generation.activeAcquisitions != 0 || generation.pool.getHikariPoolMXBean().getActiveConnections() != 0)
                    return false;
            }
            log.info("Closing retired PostgreSQL pool {} after credential rotation. All connections returned",
                    generation.name);
            dispose(generation);
            return true;
        });
    }

    private static void revoke(OpenBaoSessions.Session session) {
        try {
            session.revoke();
        } catch (RuntimeException ex) {
            log.warn("Could not revoke PostgreSQL OpenBao session, its TTL still applies");
        }
    }

    private static void dispose(Generation generation) {
        generation.pool.close();
        revoke(generation.session);
    }

    @Override
    public synchronized void close() {
        synchronized (this.routing) {
            if (this.current == null) return;
            this.retired.add(this.current);
            this.current = null;
        }
        this.retired.forEach(generation -> {
            log.info("Closing PostgreSQL pool {} during data source shutdown", generation.name);
            dispose(generation);
        });
        this.retired.clear();
    }
}
