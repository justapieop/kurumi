package dev.justapie.kurumi.infrastructure.auth.oauth2;

import dev.justapie.kurumi.domain.user.UserId;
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
import java.util.Optional;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

@Component
@RequiredArgsConstructor
final class OAuth2State {
    enum Flow { LOGIN, REGISTER, LINK }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Duration TTL = Duration.ofMinutes(5);
    private final StringRedisTemplate redis;

    static String generate() {
        var bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    void store(String session, String state, ClientRegistration client, String verifier,
               Flow flow, Optional<UserId> linkTo) {
        this.redis.opsForValue().set(key(session, state, client.getRegistrationId()),
                prefix(client, flow, linkTo) + verifier, TTL);
    }

    Pending consume(String session, String state, String provider) {
        if (!state.matches("[A-Za-z0-9_-]{43}")) throw new OAuth2LoginFailure(BAD_REQUEST);
        String pending = this.redis.opsForValue().getAndDelete(key(session, state, provider));
        if (pending == null) throw new OAuth2LoginFailure(BAD_REQUEST);
        if (pending.startsWith("register:")) return new Pending(Flow.REGISTER, pending);
        if (pending.startsWith("link:")) return new Pending(Flow.LINK, pending);
        return new Pending(Flow.LOGIN, pending);
    }

    record Pending(Flow flow, String value) {
        @Override
        public String toString() {
            return "Pending[redacted]";
        }

        String verifier(ClientRegistration client, Optional<UserId> linkTo) {
            var expected = prefix(client, flow, linkTo);
            if (!value.startsWith(expected) || value.length() == expected.length()) {
                throw new OAuth2LoginFailure(BAD_REQUEST);
            }
            return value.substring(expected.length());
        }
    }

    // The callback cannot select the operation or supply a target account.
    private static String prefix(ClientRegistration client, Flow flow, Optional<UserId> linkTo) {
        var registration = fingerprint(client);
        return switch (flow) {
            case LOGIN -> registration + ":";
            case REGISTER -> "register:" + digest("register", registration) + ":";
            case LINK -> "link:" + digest(registration, linkTo.orElseThrow().value()) + ":";
        };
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
