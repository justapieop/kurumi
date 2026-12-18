package dev.justapie.kurumi.infrastructure.openbao;

import org.junit.jupiter.api.Test;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.VaultVersionedKeyValueOperations;
import org.springframework.vault.support.Versioned;

import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OpenBaoOAuth2CredentialsTest {
    @Test
    void readsOnlyTheSelectedKvEntryAndDoesNotCacheCredentials() {
        var database = mock(RotatingDataSource.class);
        var vault = mock(VaultOperations.class);
        var kv = mock(VaultVersionedKeyValueOperations.class);
        when(database.withVault(any())).thenAnswer(call ->
                call.<Function<VaultOperations, ?>>getArgument(0).apply(vault));
        when(vault.opsForVersionedKeyValue("kurumi-config")).thenReturn(kv);
        var source = new OpenBaoOAuth2Credentials(database);
        assertThrows(IllegalArgumentException.class, () -> source.load("../other"));
        verifyNoInteractions(vault);
        var path = "prod/oauth/company-sso";
        when(kv.get(path)).thenReturn(Versioned.create(Map.of("CLIENT_ID", "id", "CLIENT_SECRET", "one")))
                .thenReturn(Versioned.create(Map.of("CLIENT_ID", "id", "CLIENT_SECRET", "two")))
                .thenReturn(Versioned.create(Map.of("CLIENT_ID", "id", "CLIENT_SECRET", " ")));
        var first = source.load("company-sso");
        assertEquals("id", first.clientId());
        assertEquals("one", first.clientSecret());
        assertFalse(first.toString().contains("one"));
        assertEquals("two", source.load("company-sso").clientSecret());
        assertThrows(IllegalStateException.class, () -> source.load("company-sso"));
        assertThrows(IllegalStateException.class, () -> source.load("missing"));
        verify(kv, times(3)).get(path);
        verify(kv).get("prod/oauth/missing");
        verifyNoMoreInteractions(kv);
    }
}
