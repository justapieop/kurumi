package dev.justapie.kurumi.infrastructure.auth.oauth2;

import dev.justapie.kurumi.domain.user.UserId;
import dev.justapie.kurumi.domain.user.UserState;
import dev.justapie.kurumi.infrastructure.auth.LoginMethodAccess;
import dev.justapie.kurumi.infrastructure.auth.LoginMethodRegistry;
import dev.justapie.kurumi.infrastructure.auth.providers.OAuth2Provider;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.springframework.http.HttpStatus.*;

@Component
@RequiredArgsConstructor
final class OAuth2Registrations {
    private final LoginMethodAccess methods;
    private final OAuth2Provider provider;
    private final JdbcTemplate database;
    private final ObjectProvider<OAuth2Credentials.Source> credentials;

    ClientRegistration load(String id) {
        if (!LoginMethodRegistry.isValid(id) || "password".equals(id) || !this.methods.isEnabled(id)) {
            throw new OAuth2LoginFailure(NOT_FOUND);
        }
        var callback = this.provider.callbackUrl(id).filter(URI::isAbsolute)
                .orElseThrow(() -> new OAuth2LoginFailure(SERVICE_UNAVAILABLE));

        var registration = this.database.query("""
                SELECT p.authorization_uri, p.token_uri, p.user_info_uri, p.user_id_attribute,
                       p.scopes, p.client_authentication_method
                FROM oauth_providers p JOIN login_methods m ON m.id = p.provider_id
                WHERE p.provider_id = ? AND m.enabled AND m.type = 'OAUTH2'
                """, (row, n) -> ClientRegistration.withRegistrationId(id)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(callback.toASCIIString())
                .authorizationUri(endpoint(row.getString("authorization_uri")))
                .tokenUri(endpoint(row.getString("token_uri")))
                .userInfoUri(endpoint(row.getString("user_info_uri")))
                .userNameAttributeName(row.getString("user_id_attribute"))
                .scope(scopes(row.getString("scopes")))
                .clientAuthenticationMethod(switch (row.getString("client_authentication_method")) {
                    case "client_secret_basic" -> ClientAuthenticationMethod.CLIENT_SECRET_BASIC;
                    case "client_secret_post" -> ClientAuthenticationMethod.CLIENT_SECRET_POST;
                    default -> throw new OAuth2LoginFailure(SERVICE_UNAVAILABLE);
                }), id).stream().findFirst().orElseThrow(() -> new OAuth2LoginFailure(SERVICE_UNAVAILABLE));

        // Release the database connection before contacting OpenBao. Never cache the secret.
        var source = this.credentials.getIfAvailable();
        if (source == null) throw new OAuth2LoginFailure(SERVICE_UNAVAILABLE);
        try {
            var client = source.load(id);
            return registration.clientId(client.clientId()).clientSecret(client.clientSecret()).build();
        } catch (RuntimeException failure) {
            throw new OAuth2LoginFailure(SERVICE_UNAVAILABLE);
        }
    }

    UserId linkedUser(String providerId, String accountId) {
        return this.database.query("""
                SELECT u.value FROM external_identities e
                JOIN users u ON u.value = e.user_id
                JOIN login_methods m ON m.id = e.provider
                WHERE e.provider = ? AND e.provider_account_id = ?
                    AND u.state = ? AND u.suspended = false
                    AND m.enabled AND m.type = 'OAUTH2'
                """, (row, n) -> new UserId(row.getString(1)), providerId, accountId, UserState.ACTIVE.ordinal())
                .stream().findFirst().orElseThrow(() -> new OAuth2LoginFailure(FORBIDDEN));
    }

    private static Set<String> scopes(String value) {
        if (value.isEmpty()) return Set.of();
        var scopes = new LinkedHashSet<>(Arrays.asList(value.split(" ")));
        if (scopes.contains("openid")) throw new OAuth2LoginFailure(SERVICE_UNAVAILABLE);
        return scopes;
    }

    private static String endpoint(String endpoint) {
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException invalid) {
            throw new OAuth2LoginFailure(SERVICE_UNAVAILABLE);
        }
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawFragment() != null
                || uri.getHost().equalsIgnoreCase("localhost") || uri.getHost().startsWith("[")
                || uri.getHost().matches("[0-9.]+")) {
            throw new OAuth2LoginFailure(SERVICE_UNAVAILABLE);
        }
        return uri.toASCIIString();
    }
}
