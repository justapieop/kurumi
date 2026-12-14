package dev.justapie.kurumi.infrastructure.common.openbao;

import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.vault.core.VaultOperations;

public final class OpenBaoResources {
    public record Names(String postgresRole, String redisRole, String transitKey) {}

    private @Nullable Names names;

    // Only absence permits fallback. In particular, never turn a denied KV read into a host change.
    public static String url(VaultOperations vault, String path, String field, String fallback) {
        var entry = vault.opsForVersionedKeyValue("kurumi-config").get(path);
        if (entry == null || !entry.hasData() || !entry.getRequiredData().containsKey(field)) return fallback;
        var value = entry.getRequiredData().get(field);
        if (value instanceof String url && !url.isBlank()) return url;
        throw new IllegalStateException("Invalid " + field + " in kurumi-config/" + path);
    }

    // Reuse the first pool's login. Keep a single KV version for all pools and signing.
    public synchronized Names get(VaultOperations vault) {
        if (this.names == null) {
            var entry = vault.opsForVersionedKeyValue("kurumi-config").get("prod/resources");
            if (entry == null || !entry.hasData()) {
                throw new IllegalStateException("Missing OpenBao KV entry kurumi-config/prod/resources");
            }
            var data = entry.getRequiredData();
            this.names = new Names(name(data, "POSTGRES_ROLE"), name(data, "REDIS_ROLE"), name(data, "TRANSIT_KEY"));
        }
        return this.names;
    }

    private static String name(Map<String, Object> data, String field) {
        if (data.get(field) instanceof String value && value.matches("[A-Za-z0-9_-]+")) return value;
        throw new IllegalStateException("Missing or invalid " + field + " in kurumi-config/prod/resources");
    }
}
