package dev.justapie.kurumi.infrastructure.common.openbao;

import dev.justapie.kurumi.infrastructure.common.security.MlDsa;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.oauth2.jwt.JwtException;

@Slf4j
public final class TransitPublicKeys {
    private final String name;
    private final Pattern kid;
    private final RotatingDataSource sessions;
    private final Clock clock;
    private Instant refreshAt = Instant.MIN;
    private int latestVersion;
    private boolean refreshedOnMiss;
    private Map<String, PublicKey> keys = Map.of();

    public TransitPublicKeys(String name, RotatingDataSource sessions, Clock clock) {
        this.name = name;
        this.kid = Pattern.compile(Pattern.quote(name) + ":v[1-9][0-9]{0,9}");
        this.sessions = sessions;
        this.clock = clock;
    }

    public synchronized PublicKey find(String id) {
        if (!this.kid.matcher(id).matches()) return null;
        Instant now = this.clock.instant();
        if (!now.isBefore(this.refreshAt)) {
            this.refresh(now, false);
        } else if (!this.keys.containsKey(id) && !this.keys.isEmpty() && !this.refreshedOnMiss) {
            // A peer may already be signing with a new version. Bound extra reads for unknown kids.
            this.refresh(now, true);
        }
        return this.keys.get(id);
    }

    public synchronized int latestSigningVersion() {
        Instant now = this.clock.instant();
        if (!now.isBefore(this.refreshAt)) this.refresh(now, false);
        if (this.keys.isEmpty()) throw new JwtException("No usable Transit signing version");
        return this.latestVersion;
    }

    private void refresh(Instant now, boolean onMiss) {
        this.refreshAt = now.plusSeconds(5);
        this.refreshedOnMiss = onMiss;
        this.keys = Map.of();
        var response = this.sessions.withVault(vault -> vault.read("transit/keys/" + this.name));
        if (response == null) throw new JwtException("Missing Transit key metadata");
        var metadata = response.getRequiredData();
        if (!"mldsa-65".equals(metadata.get("type")) || !(metadata.get("keys") instanceof Map<?, ?> versions)) {
            throw new JwtException("Expected an ML-DSA-65 Transit key");
        }
        int minimum = metadata.get("min_decryption_version") instanceof Number n ? n.intValue() : 1;
        var loaded = new HashMap<String, PublicKey>();
        for (var entry : versions.entrySet()) {
            int version = Integer.parseInt(entry.getKey().toString());
            if (version < minimum) continue;
            if (!(entry.getValue() instanceof Map<?, ?> details) || !(details.get("public_key") instanceof String raw)) {
                throw new JwtException("Missing versioned Transit public key");
            }
            loaded.put(this.name + ":v" + version, decode(raw));
        }
        if (!(metadata.get("latest_version") instanceof Number latest) || latest.intValue() < 1
                || !loaded.containsKey(this.name + ":v" + latest.intValue())) {
            throw new JwtException("Missing latest Transit signing key");
        }
        this.keys = Map.copyOf(loaded);
        if (this.latestVersion != 0 && this.latestVersion != latest.intValue()) {
            log.info("OpenBao Transit signing key version changed from {} to {}", this.latestVersion, latest.intValue());
        }
        this.latestVersion = latest.intValue();
    }

    private static PublicKey decode(String encoded) {
        try {
            byte[] raw = Base64.getDecoder().decode(encoded);
            if (raw.length != 1952) throw new JwtException("Invalid ML-DSA-65 public key length");
            var spec = new EncodedKeySpec(raw) {
                @Override public String getFormat() { return "RAW"; }
            };
            return KeyFactory.getInstance(MlDsa.ALG.getName()).generatePublic(spec);
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            throw new JwtException("Invalid Transit public key", e);
        }
    }
}
