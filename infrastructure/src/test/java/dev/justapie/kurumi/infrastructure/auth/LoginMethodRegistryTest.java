package dev.justapie.kurumi.infrastructure.auth;

import dev.justapie.kurumi.infrastructure.auth.providers.PasswordProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class LoginMethodRegistryTest {
    @Test
    void discoversPasswordOnceAndRejectsDuplicates() {
        var password = new PasswordProvider();
        var registry = new LoginMethodRegistry(List.of(password));
        assertEquals(Set.of("password"), registry.methods());
        assertTrue(registry.supports("password"));
        assertFalse(registry.supports(null));
        assertFalse(registry.supports("PASSWORD"));
        assertThrows(UnsupportedOperationException.class, () -> registry.methods().clear());
        assertThrows(IllegalStateException.class, () -> new LoginMethodRegistry(List.of(password, password)));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", " password", "PASSWORD", "pass/word", "password\n", "0password",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void rejectsInvalidProviderIds(String id) {
        assertThrows(IllegalStateException.class, () -> new LoginMethodRegistry(List.of(() -> id)));
    }
}
