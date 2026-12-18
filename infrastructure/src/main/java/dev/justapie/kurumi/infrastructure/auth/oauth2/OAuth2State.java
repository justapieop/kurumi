package dev.justapie.kurumi.infrastructure.auth.oauth2;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

@Component
@RequiredArgsConstructor
final class OAuth2State {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Duration TTL = Duration.ofMinutes(5);
    private final StringRedisTemplate redis;

    static String generate() {
        var bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    void store(String session, String state, ClientRegistration client, String verifier) {
        this.redis.opsForValue().set(key(session, state, client.getRegistrationId()),
                fingerprint(client) + ":" + verifier, TTL);
    }

    String consume(String session, String state, String provider) {
        if (!state.matches("[A-Za-z0-9_-]{43}")) throw new OAuth2LoginFailure(BAD_REQUEST);
        String pending = this.redis.opsForValue().getAndDelete(key(session, state, provider));
        if (pending == null) throw new OAuth2LoginFailure(BAD_REQUEST);
        return pending;
    }

    static String verifier(String pending, ClientRegistration client) {
        var prefix = fingerprint(client) + ":";
        if (!pending.startsWith(prefix) || pending.length() == prefix.length()) {
            throw new OAuth2LoginFailure(BAD_REQUEST);
        }
        return pending.substring(prefix.length());
    }

    private static String key(String session, String state, String provider) {
        return "kurumi::oauth2::" + digest(session, state, provider);
    }

    // Bind the flow to the original registration, allowing only the client secret to rotate.
    private static String fingerprint(ClientRegistration client) {
        var endpoints = client.getProviderDetails();
        return digest(client.getRegistrationId(), client.getClientId(), client.getRedirectUri(),
                endpoints.getAuthorizationUri(), endpoints.getTokenUri(), endpoints.getUserInfoEndpoint().getUri(),
                endpoints.getUserInfoEndpoint().getUserNameAttributeName(), String.join(" ", client.getScopes()),
                client.getClientAuthenticationMethod().getValue());
    }

    private static String digest(String... values) {
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            for (var value : values) {
                sha.update(value.getBytes(StandardCharsets.UTF_8));
                sha.update((byte) 0);
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(sha.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
