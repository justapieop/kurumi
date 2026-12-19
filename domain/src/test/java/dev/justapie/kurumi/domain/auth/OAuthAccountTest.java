package dev.justapie.kurumi.domain.auth;

import dev.justapie.kurumi.domain.user.UserId;
import dev.justapie.kurumi.domain.user.UserState;
import org.junit.jupiter.api.Test;

import java.util.List;

import static dev.justapie.kurumi.domain.auth.OAuthAccount.LinkStatus.*;
import static org.junit.jupiter.api.Assertions.*;

class OAuthAccountTest {
    private final UserId user = new UserId("user");
    private final ExternalIdentity linked = new ExternalIdentity("team", "Abc");

    @Test
    void providerScopesTheExactAccountId() {
        var account = new OAuthAccount(user, UserState.ACTIVE, List.of(linked));
        assertEquals(ALREADY_LINKED, account.linkStatus(new ExternalIdentity("team", "Abc")));
        assertEquals(PROVIDER_TAKEN, account.linkStatus(new ExternalIdentity("team", "abc")));
        assertEquals(AVAILABLE, account.linkStatus(new ExternalIdentity("other", "Abc")));
        assertThrows(IllegalArgumentException.class, () -> new OAuthAccount(user, UserState.ACTIVE,
                List.of(linked, new ExternalIdentity("team", "def"))));
    }

    @Test
    void rejectsInvalidIdentitiesAndRedactsAccountIds() {
        assertThrows(IllegalArgumentException.class, () -> new ExternalIdentity(" ", "abc"));
        assertThrows(IllegalArgumentException.class, () -> new ExternalIdentity("team", " "));
        assertThrows(IllegalArgumentException.class, () -> new ExternalIdentity("team", "x".repeat(256)));
        assertFalse(linked.toString().contains(linked.accountId()));
    }
}
