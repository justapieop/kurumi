package dev.justapie.kurumi.infrastructure.common.openbao;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.vault.authentication.AppRoleAuthentication;
import org.springframework.vault.authentication.AppRoleAuthenticationOptions;
import org.springframework.vault.authentication.LoginToken;
import org.springframework.vault.client.RestTemplateBuilder;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.VaultTemplate;
import org.springframework.vault.support.VaultResponse;
import org.springframework.vault.support.VaultToken;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Slf4j
@RequiredArgsConstructor
@Accessors(fluent = true)
public final class OpenBaoSessions {
    @Getter private final RestTemplateBuilder client;
    private final String role;
    private final Path wrapperFile;
    @Getter private final Clock clock;
    @Getter private final @Nullable Path secretFile;
    private @Nullable LoginFailure failure;
    private final Map<Path, FailureWindow> failedLogins = new ConcurrentHashMap<>();

    private record LoginFailure(byte[] fingerprint, Instant retryAt, int delaySeconds) {}

    static final class LoginDeferredException extends IllegalStateException {
        private LoginDeferredException(String message) {
            super(message);
        }
    }

    public Session login() {
        return login(wrapperFile);
    }

    boolean authenticationFailed() {
        return !failedLogins.isEmpty();
    }

    public Session login(Path wrappingTokenFile) {
        if (secretFile == null) return trackedLogin(wrappingTokenFile);
        // Publish the outcome before the next pool can attempt the shared SecretID.
        synchronized (this) {
            return trackedLogin(secretFile);
        }
    }

    private Session trackedLogin(Path file) {
        // A successful wrapped login for one pool must not clear the other pool's failure.
        try {
            var session = secretFile == null ? loginWrapped(file) : loginWithSecretId(file);
            var previous = failedLogins.remove(file);
            if (previous != null) previous.recovered(clock.instant(), log, "OpenBao AppRole login");
            return session;
        } catch (LoginDeferredException deferred) {
            // No login request was made on this poll.
            throw deferred;
        } catch (RuntimeException ex) {
            boolean rejected = failure != null && failure.retryAt().equals(Instant.MAX);
            failedLogins.compute(file, (ignored, previous) -> FailureWindow.record(
                    previous, clock.instant(), log, "OpenBao AppRole login",
                    rejected ? "Waiting for a different SecretID" : "Check login file and OpenBao availability"));
            // Spring may print this exception during startup. Discard file paths and server responses.
            throw new LoginDeferredException(rejected
                    ? "OpenBao rejected AppRole login, replace the SecretID file"
                    : "OpenBao AppRole login failed");
        }
    }

    private Session loginWrapped(Path wrappingTokenFile) {
        var options = AppRoleAuthenticationOptions.builder()
                .roleId(AppRoleAuthenticationOptions.RoleId.provided(role))
                .secretId(AppRoleAuthenticationOptions.SecretId.wrapped(VaultToken.of(read(wrappingTokenFile)))).build();
        Instant start = clock.instant();
        var token = new AppRoleAuthentication(options, client.build()).login();
        if (!(token instanceof LoginToken login) || !login.getLeaseDuration().isPositive() || login.isBatchToken()) {
            throw new IllegalStateException("Expected an AppRole service token with a positive TTL");
        }
        return new Session(new VaultTemplate(client, () -> token), start, login.getLeaseDuration(), login.isRenewable());
    }

    private static String read(Path file) {
        try {
            String value = Files.readString(file).strip();
            if (value.isBlank()) throw new IllegalStateException("Empty OpenBao login file");
            return value;
        } catch (IOException ex) {
            throw new UncheckedIOException("Cannot read OpenBao login file", ex);
        }
    }

    // Both pools share this bean. Read inside the lock so a waiting pool sees any replacement
    // and cannot race the first pool's rejection. Existing sessions never take this lock.
    private Session loginWithSecretId(Path file) {
        String secretId = read(file);
        byte[] fingerprint = fingerprint(secretId);
        var previous = failure;
        if (previous != null && !MessageDigest.isEqual(previous.fingerprint(), fingerprint)) previous = null;
        if (previous != null && clock.instant().isBefore(previous.retryAt())) {
            throw new LoginDeferredException("OpenBao login deferred for the current SecretID");
        }
        try {
            var session = authenticate(secretId);
            failure = null;
            return session;
        } catch (RestClientException ex) {
            int status = ex instanceof RestClientResponseException response ? response.getStatusCode().value() : 0;
            if (status == 400 || status == 401 || status == 403) {
                failure = new LoginFailure(fingerprint, Instant.MAX, 0);
                log.debug("OpenBao login rejected (HTTP {}), waiting for a different SecretID", status);
                throw ex;
            }
            int delay = previous == null ? 5 : Math.min(60, previous.delaySeconds() * 2);
            failure = new LoginFailure(fingerprint, clock.instant().plusSeconds(delay), delay);
            log.debug("OpenBao login retry deferred for {}s", delay);
            throw ex;
        }
    }

    private static byte[] fingerprint(String secretId) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(secretId.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    // Spring Vault's LoginToken discards the login metadata needed for SecretID rotation.
    private Session authenticate(String secretId) {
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
    @Slf4j
    @Accessors(fluent = true)
    public static final class Session {
        @Getter(AccessLevel.PROTECTED) private final VaultOperations vault;
        @Getter(AccessLevel.PACKAGE) private final @Nullable String roleName;
        @Getter private Instant expires;
        private Instant renewAt;
        private Instant retryUntil;
        private boolean renewable;
        private @Nullable FailureWindow renewalFailures;

        public Session(VaultOperations vault, Instant issued, Duration ttl, boolean renewable) {
            this(vault, issued, ttl, renewable, null);
        }

        private Session(VaultOperations vault, Instant issued, Duration ttl, boolean renewable, @Nullable String roleName) {
            this.vault = vault;
            this.roleName = roleName;
            schedule(issued, ttl, renewable);
        }

        private void schedule(Instant issued, Duration ttl, boolean renewable) {
            this.renewable = renewable;
            expires = issued.plus(ttl);
            renewAt = issued.plus(ttl.dividedBy(2));
            retryUntil = expires.minus(ttl.dividedBy(4));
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
                if (renewalFailures != null) {
                    renewalFailures.recovered(now, log, "OpenBao session renewal");
                    renewalFailures = null;
                }
                // A max-TTL cap can return success without extending the session.
                if (!now.plus(duration).isAfter(expires)) {
                    renewable = false;
                    return true;
                }
                schedule(now, duration, Boolean.TRUE.equals(auth.get("renewable")));
                return false;
            } catch (RuntimeException failure) {
                renewalFailures = FailureWindow.record(renewalFailures, now, log, "OpenBao session renewal",
                        "Check OpenBao availability and renewal permissions");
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
