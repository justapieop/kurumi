package dev.justapie.kurumi.infrastructure.common.openbao;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import org.springframework.vault.authentication.AppRoleAuthentication;
import org.springframework.vault.authentication.AppRoleAuthenticationOptions;
import org.springframework.vault.authentication.LoginToken;
import org.springframework.vault.client.RestTemplateBuilder;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.VaultTemplate;
import org.springframework.vault.support.VaultToken;

record OpenBaoSessions(RestTemplateBuilder client, String role, Path wrapperFile, Clock clock) {
    Session login() {
        return login(wrapperFile);
    }

    Session login(Path wrappingTokenFile) {
        try {
            var wrapper = VaultToken.of(Files.readString(wrappingTokenFile).strip());
            var options = AppRoleAuthenticationOptions.builder()
                    .roleId(AppRoleAuthenticationOptions.RoleId.provided(role))
                    .secretId(AppRoleAuthenticationOptions.SecretId.wrapped(wrapper)).build();
            Instant start = clock.instant();
            var token = new AppRoleAuthentication(options, client.build()).login();
            if (!(token instanceof LoginToken login) || !login.getLeaseDuration().isPositive() || login.isBatchToken()) {
                throw new IllegalStateException("Expected an AppRole service token with a positive TTL");
            }
            return new Session(new VaultTemplate(client, () -> token), start.plus(login.getLeaseDuration()));
        } catch (IOException ex) {
            throw new UncheckedIOException("Cannot read OpenBao wrapping token", ex);
        }
    }

    record Session(VaultOperations vault, Instant expires) {
        void revoke() {
            vault.write("auth/token/revoke-self", Map.of());
        }
    }

    static String required(Map<String, Object> data, String key) {
        if (data.get(key) instanceof String value && !value.isBlank()) return value;
        throw new IllegalStateException("OpenBao credential is missing " + key);
    }
}
