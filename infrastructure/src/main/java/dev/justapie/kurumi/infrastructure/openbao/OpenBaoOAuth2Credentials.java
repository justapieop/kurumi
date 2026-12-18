package dev.justapie.kurumi.infrastructure.openbao;

import dev.justapie.kurumi.infrastructure.auth.LoginMethodRegistry;
import dev.justapie.kurumi.infrastructure.auth.oauth2.OAuth2Credentials;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("prod")
@RequiredArgsConstructor
public final class OpenBaoOAuth2Credentials implements OAuth2Credentials.Source {
    private final RotatingDataSource database;

    @Override
    public OAuth2Credentials load(String provider) {
        if (!LoginMethodRegistry.isValid(provider)) {
            throw new IllegalArgumentException("Invalid OAuth provider ID");
        }
        return this.database.withVault(vault -> {
            var entry = vault.opsForVersionedKeyValue("kurumi-config").get("prod/oauth/" + provider);
            if (entry == null || !entry.hasData()) {
                throw new IllegalStateException("OAuth credentials are unavailable");
            }
            var data = entry.getRequiredData();
            return new OAuth2Credentials(OpenBaoSessions.required(data, "CLIENT_ID"),
                    OpenBaoSessions.required(data, "CLIENT_SECRET"));
        });
    }
}
