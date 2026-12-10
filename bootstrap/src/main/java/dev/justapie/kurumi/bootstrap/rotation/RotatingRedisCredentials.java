package dev.justapie.kurumi.bootstrap.rotation;

import redis.clients.jedis.RedisCredentials;
import redis.clients.jedis.DefaultRedisCredentials;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.vault.core.VaultOperations;

final class RotatingRedisCredentials {
    private static final Logger LOG = LoggerFactory.getLogger(RotatingRedisCredentials.class);
    private final Supplier<VaultOperations> vault;
    private final String path;
    private final Consumer<RedisCredentials> probe;
    private int version;
    private volatile RedisCredentials credentials;

    RotatingRedisCredentials(Supplier<VaultOperations> vault, String environment, Consumer<RedisCredentials> probe) {
        this.vault = vault;
        this.path = environment + "/redis";
        this.probe = probe;
        load();
    }

    RedisCredentials current() {
        return credentials;
    }

    @Scheduled(fixedDelayString = "${kurumi.rotation.poll-interval:5s}")
    synchronized void refresh() {
        try {
            load();
        } catch (RuntimeException ex) {
            LOG.warn("Redis credential refresh failed ({}), retaining verified credentials", ex.getClass().getSimpleName());
        }
    }

    private void load() {
        var entry = Objects.requireNonNull(vault.get().opsForVersionedKeyValue("kurumi-config").get(path),
                "Missing Redis KV entry");
        int next = entry.getVersion().getVersion();
        if (next <= version) return;
        var data = entry.getRequiredData();
        var candidate = new DefaultRedisCredentials(OpenBaoSessions.required(data, "username"),
                OpenBaoSessions.required(data, "password"));
        probe.accept(candidate);
        credentials = candidate;
        version = next;
        LOG.info("Applied Redis credential KV version {}", next);
    }
}
