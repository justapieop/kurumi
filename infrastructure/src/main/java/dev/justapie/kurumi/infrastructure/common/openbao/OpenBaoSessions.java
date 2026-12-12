package dev.justapie.kurumi.infrastructure.common.openbao;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;
import org.springframework.vault.authentication.AppRoleAuthentication;
import org.springframework.vault.authentication.AppRoleAuthenticationOptions;
import org.springframework.vault.authentication.LoginToken;
import org.springframework.vault.client.RestTemplateBuilder;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.VaultTemplate;
import org.springframework.vault.support.VaultResponse;
import org.springframework.vault.support.VaultToken;

public record OpenBaoSessions(RestTemplateBuilder client, String role, Path wrapperFile, Clock clock, @Nullable Path secretFile) {
    public Session login() {
        return login(wrapperFile);
    }

    public Session login(Path wrappingTokenFile) {
        try {
            String value = Files.readString(secretFile == null ? wrappingTokenFile : secretFile).strip();
            if (value.isBlank()) throw new IllegalStateException("Empty OpenBao login file");
            if (secretFile != null) return loginWithSecretId(value);
            var options = AppRoleAuthenticationOptions.builder()
                    .roleId(AppRoleAuthenticationOptions.RoleId.provided(role))
                    .secretId(AppRoleAuthenticationOptions.SecretId.wrapped(VaultToken.of(value))).build();
            Instant start = clock.instant();
            var token = new AppRoleAuthentication(options, client.build()).login();
            if (!(token instanceof LoginToken login) || !login.getLeaseDuration().isPositive() || login.isBatchToken()) {
                throw new IllegalStateException("Expected an AppRole service token with a positive TTL");
            }
            return new Session(new VaultTemplate(client, () -> token), start, login.getLeaseDuration(), login.isRenewable());
        } catch (IOException ex) {
            throw new UncheckedIOException("Cannot read OpenBao login file", ex);
        }
    }

    // Spring Vault's LoginToken discards the login metadata needed for SecretID rotation.
    private Session loginWithSecretId(String secretId) {
        Instant start = clock.instant();
        var response = client.build().postForObject("auth/approle/login",
                Map.of("role_id", role, "secret_id", secretId), VaultResponse.class);
        var auth = response == null ? null : response.getAuth();
        if (auth == null || !"service".equals(auth.get("token_type"))
                || !(auth.get("lease_duration") instanceof Number ttl) || ttl.longValue() <= 0) {
            throw new IllegalStateException("Expected an AppRole service token with a positive TTL");
        }
        var token = VaultToken.of(required(auth, "client_token"));
        String roleName = auth.get("metadata") instanceof Map<?, ?> metadata
                && metadata.get("role_name") instanceof String name ? name : null;
        return new Session(new VaultTemplate(client, () -> token), start, Duration.ofSeconds(ttl.longValue()),
                Boolean.TRUE.equals(auth.get("renewable")), roleName);
    }

    // Owned by one pool generation. Only its synchronized refresh loop mutates the deadlines.
    public static final class Session {
        private final VaultOperations vault;
        private final @Nullable String roleName;
        private Instant expires;
        private Instant renewAt;
        private Instant retryUntil;
        private boolean renewable;

        public Session(VaultOperations vault, Instant issued, Duration ttl, boolean renewable) {
            this(vault, issued, ttl, renewable, null);
        }

        private Session(VaultOperations vault, Instant issued, Duration ttl, boolean renewable, @Nullable String roleName) {
            this.vault = vault;
            this.roleName = roleName;
            schedule(issued, ttl, renewable);
        }

        @Nullable String roleName() {
            return roleName;
        }

        private void schedule(Instant issued, Duration ttl, boolean renewable) {
            this.renewable = renewable;
            expires = issued.plus(ttl);
            renewAt = issued.plus(ttl.dividedBy(2));
            retryUntil = expires.minus(ttl.dividedBy(4));
        }

        protected VaultOperations vault() {
            return vault;
        }

        public Instant expires() {
            return expires;
        }

        public boolean needsReplacement(Instant now) {
            if (now.isBefore(renewAt)) return false;
            if (!renewable || !now.isBefore(expires)) return true;
            try {
                var response = vault.write("auth/token/renew-self", Map.of());
                var auth = response == null ? null : response.getAuth();
                if (auth == null || !(auth.get("lease_duration") instanceof Number ttl) || ttl.longValue() <= 0) {
                    throw new IllegalStateException("Missing renewal TTL");
                }
                var duration = Duration.ofSeconds(ttl.longValue());
                // A max-TTL cap can return success without extending the session.
                if (!now.plus(duration).isAfter(expires)) {
                    renewable = false;
                    return true;
                }
                schedule(now, duration, Boolean.TRUE.equals(auth.get("renewable")));
                return false;
            } catch (RuntimeException failure) {
                LoggerFactory.getLogger(Session.class).warn("OpenBao session renewal failed ({})",
                        failure.getClass().getSimpleName());
                return !now.isBefore(retryUntil);
            }
        }

        public void revoke() {
            vault.write("auth/token/revoke-self", Map.of());
        }
    }

    public static String required(Map<String, Object> data, String key) {
        if (data.get(key) instanceof String value && !value.isBlank()) return value;
        throw new IllegalStateException("OpenBao credential is missing " + key);
    }
}
