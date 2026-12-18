package dev.justapie.kurumi.infrastructure.auth;

import dev.justapie.kurumi.infrastructure.auth.providers.OAuth2Provider;
import dev.justapie.kurumi.infrastructure.auth.providers.PasswordProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class LoginMethodRegistryTest {
    private record Provider(String type, Optional<String> fixedId) implements LoginMethodProvider {}

    @Test
    void matchesFixedAndDynamicProvidersByType() {
        var registry = new LoginMethodRegistry(List.of(new PasswordProvider(), new OAuth2Provider("")));
        assertEquals(Set.of("password"), registry.fixedIds());
        assertThrows(UnsupportedOperationException.class, () -> registry.fixedIds().clear());
        assertTrue(registry.supports("password", "PASSWORD"));
        assertTrue(registry.supports("example-id", "OAUTH2"));
        assertFalse(registry.supports("password", "OAUTH2"));
        assertFalse(registry.supports("example-id", "PASSWORD"));
        assertFalse(registry.supports("example-id", "LEGACY"));
        assertFalse(registry.supports("example-id", "OIDC"));
        assertFalse(registry.supports("example-id", null));
        assertFalse(new LoginMethodRegistry(List.of(new PasswordProvider())).supports("example-id", "OAUTH2"));
    }

    @Test
    void rejectsDuplicateTypesAndFixedIdentifiers() {
        var password = new PasswordProvider();
        assertThrows(IllegalStateException.class, () -> new LoginMethodRegistry(List.of(password, password)));
        assertThrows(IllegalStateException.class, () -> new LoginMethodRegistry(List.of(password,
                new Provider("OTHER", Optional.of("password")))));
        assertThrows(IllegalStateException.class, () -> new LoginMethodRegistry(List.of(
                new OAuth2Provider(""), new OAuth2Provider(""))));
    }

    @Test
    void buildsCallbackPathsWithoutUsingTheRequestHost() {
        assertEquals("/auth/oauth2/callback/company-sso",
                new OAuth2Provider("").callbackUrl("company-sso").orElseThrow().toString());
        assertEquals("http://localhost:8080/auth/oauth2/callback/example",
                new OAuth2Provider("http://localhost:8080").callbackUrl("example").orElseThrow().toString());
        assertTrue(new OAuth2Provider("").callbackUrl("../example").isEmpty());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", " password", "PASSWORD", "pass/word", "password\n", "0password",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void rejectsInvalidProviderIds(String id) {
        var registry = new LoginMethodRegistry(List.of(new OAuth2Provider("")));
        assertFalse(registry.supports(id, "OAUTH2"));
        if (id != null) {
            assertThrows(IllegalStateException.class, () -> new LoginMethodRegistry(List.of(
                    new Provider("OTHER", Optional.of(id)))));
        }
    }
}
