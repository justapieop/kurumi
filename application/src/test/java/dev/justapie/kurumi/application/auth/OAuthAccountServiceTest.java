package dev.justapie.kurumi.application.auth;

import dev.justapie.kurumi.application.auth.ports.out.OAuthAccountRepository;
import dev.justapie.kurumi.application.auth.ports.out.OAuthProviders;
import dev.justapie.kurumi.application.auth.ports.out.OAuthSession;
import dev.justapie.kurumi.application.auth.services.OAuthAccountService;
import dev.justapie.kurumi.domain.auth.ExternalIdentity;
import dev.justapie.kurumi.domain.auth.OAuthAccount;
import dev.justapie.kurumi.domain.user.User;
import dev.justapie.kurumi.domain.user.UserId;
import dev.justapie.kurumi.domain.user.UserState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static dev.justapie.kurumi.application.auth.OAuthFailure.Reason.*;
import static dev.justapie.kurumi.application.auth.ports.out.OAuthProviders.Availability.*;
import static org.junit.jupiter.api.Assertions.*;

class OAuthAccountServiceTest {
    private static final UserId ALICE = new UserId("alice");
    private static final UserId BOB = new UserId("bob");
    private static final ExternalIdentity TEAM = new ExternalIdentity("team", "1");
    private static final ExternalIdentity BACKUP = new ExternalIdentity("backup", "1");

    private final Accounts accounts = new Accounts();
    private final Map<String, OAuthProviders.Availability> methods = new HashMap<>();
    private UserId caller;
    private final OAuthAccountService service = new OAuthAccountService(accounts, new OAuthProviders() {
        public boolean enabled(String provider) { return availability(provider) != DISABLED; }
        public Availability availability(String provider) { return methods.getOrDefault(provider, READY); }
    }, new OAuthSession() {
        public boolean authenticated() { return caller != null; }
        public Optional<UserId> userId() { return Optional.ofNullable(caller); }
    }, () -> ALICE);

    @Test
    void onlyExplicitRegistrationCreatesAnUnverifiedAccount() {
        rejected(ACCOUNT_INELIGIBLE, () -> service.signIn(TEAM));
        assertNull(accounts.created);
        assertEquals(UserState.UNVERIFIED, service.register(TEAM));
        assertEquals(ALICE, accounts.created.id());
        assertEquals(UserState.UNVERIFIED, accounts.created.state());
        assertEquals(TEAM, accounts.linked);

        accounts.put(ALICE, UserState.UNVERIFIED, TEAM);
        rejected(IDENTITY_IN_USE, () -> service.register(TEAM));
        rejected(ACCOUNT_INELIGIBLE, () -> service.signIn(TEAM));
        accounts.put(ALICE, UserState.ACTIVE, TEAM);
        assertEquals(ALICE, service.signIn(TEAM));
        accounts.put(ALICE, UserState.SUSPENDED, TEAM);
        rejected(ACCOUNT_INELIGIBLE, () -> service.signIn(TEAM));
    }

    @Test
    void rejectsDisabledProvidersAndAuthenticatedRegistration() {
        methods.put("team", DISABLED);
        rejected(PROVIDER_DISABLED, () -> service.register(TEAM));
        caller = BOB;
        rejected(ALREADY_SIGNED_IN, () -> service.register(BACKUP));
        assertNull(accounts.created);
    }

    @Test
    void linkingChecksTheInitiatorAndBothSidesOfOwnership() {
        accounts.put(ALICE, UserState.ACTIVE, TEAM);
        accounts.put(BOB, UserState.ACTIVE, BACKUP);
        rejected(AUTHENTICATION_REQUIRED, service::requireActiveUser);
        caller = ALICE;
        assertEquals(ALICE, service.requireActiveUser());
        rejected(INVALID_INITIATOR, () -> service.link(BOB, BACKUP));
        rejected(IDENTITY_IN_USE, () -> service.link(ALICE, BACKUP));
        rejected(PROVIDER_ALREADY_LINKED, () -> service.link(ALICE, new ExternalIdentity("team", "2")));
        service.link(ALICE, TEAM);
        assertNull(accounts.linked);
        var newIdentity = new ExternalIdentity("backup", "2");
        service.link(ALICE, newIdentity);
        assertEquals(newIdentity, accounts.linked);
        accounts.put(ALICE, UserState.SUSPENDED, TEAM);
        rejected(ACCOUNT_INELIGIBLE, () -> service.link(ALICE, newIdentity));
    }

    @Test
    void requiresAReadyAlternativeAndCanSkipAnUnavailableProvider() {
        caller = ALICE;
        var other = new ExternalIdentity("other", "2");
        accounts.put(ALICE, UserState.ACTIVE, TEAM, other, BACKUP);
        assertEquals(List.of("backup", "other", "team"), service.linkedProviders());
        rejected(NOT_LINKED, () -> service.unlink("missing"));
        methods.put("backup", DISABLED);
        methods.put("other", DISABLED);
        rejected(LAST_SIGN_IN_METHOD, () -> service.unlink("team"));
        methods.put("backup", OAuthProviders.Availability.UNAVAILABLE);
        rejected(OAuthFailure.Reason.UNAVAILABLE, () -> service.unlink("team"));
        assertNull(accounts.alternative);
        methods.put("other", READY);
        service.unlink("team");
        assertEquals("other", accounts.alternative);
    }

    private static void rejected(OAuthFailure.Reason reason, Executable call) {
        assertEquals(reason, assertThrows(OAuthFailure.class, call).reason());
    }

    private static final class Accounts implements OAuthAccountRepository {
        private final Map<UserId, OAuthAccount> users = new HashMap<>();
        private User created;
        private ExternalIdentity linked;
        private String alternative;

        void put(UserId user, UserState state, ExternalIdentity... links) {
            users.put(user, new OAuthAccount(user, state, List.of(links)));
        }

        public Optional<OAuthAccount> find(UserId user) {
            return Optional.ofNullable(users.get(user));
        }

        public Optional<OAuthAccount> findOwner(ExternalIdentity identity) {
            return users.values().stream().filter(user -> user.identities().contains(identity)).findFirst();
        }

        public void register(User user, ExternalIdentity identity) {
            created = user;
            linked = identity;
        }

        public void link(UserId user, ExternalIdentity identity) {
            assertEquals(ALICE, user);
            linked = identity;
        }

        public void unlink(UserId user, String provider, String alternative) {
            assertEquals(ALICE, user);
            assertEquals("team", provider);
            this.alternative = alternative;
        }
    }
}
