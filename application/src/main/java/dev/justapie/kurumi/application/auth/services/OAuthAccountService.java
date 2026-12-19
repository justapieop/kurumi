package dev.justapie.kurumi.application.auth.services;

import dev.justapie.kurumi.application.auth.OAuthFailure;
import dev.justapie.kurumi.application.auth.ports.in.OAuthAccountUseCase;
import dev.justapie.kurumi.application.auth.ports.out.OAuthAccountRepository;
import dev.justapie.kurumi.application.auth.ports.out.OAuthProviders;
import dev.justapie.kurumi.application.auth.ports.out.OAuthSession;
import dev.justapie.kurumi.application.user.ports.out.UserIdGenerator;
import dev.justapie.kurumi.domain.auth.ExternalIdentity;
import dev.justapie.kurumi.domain.auth.OAuthAccount;
import dev.justapie.kurumi.domain.user.InvalidUserParameter;
import dev.justapie.kurumi.domain.user.User;
import dev.justapie.kurumi.domain.user.UserId;
import dev.justapie.kurumi.domain.user.UserState;
import lombok.RequiredArgsConstructor;

import java.util.List;

import static dev.justapie.kurumi.application.auth.OAuthFailure.Reason.*;

@RequiredArgsConstructor
public final class OAuthAccountService implements OAuthAccountUseCase {
    private final OAuthAccountRepository accounts;
    private final OAuthProviders providers;
    private final OAuthSession session;
    private final UserIdGenerator ids;

    @Override
    public UserId signIn(ExternalIdentity identity) {
        requireEnabled(identity);
        return accounts.findOwner(identity).filter(OAuthAccount::active).map(OAuthAccount::userId)
                .orElseThrow(() -> new OAuthFailure(ACCOUNT_INELIGIBLE));
    }

    @Override
    public void requireRegistrationAllowed() {
        if (session.authenticated()) throw new OAuthFailure(ALREADY_SIGNED_IN);
    }

    @Override
    public UserState register(ExternalIdentity identity) {
        requireRegistrationAllowed();
        if (!providers.enabled(identity.provider())) throw new OAuthFailure(PROVIDER_DISABLED);
        requireUnclaimed(identity);
        try {
            var user = User.create(ids.generate());
            accounts.register(user, identity);
            return user.state();
        } catch (InvalidUserParameter invalid) {
            throw new OAuthFailure(UNAVAILABLE);
        }
    }

    @Override
    public UserId requireActiveUser() {
        return currentAccount().userId();
    }

    @Override
    public void link(UserId initiator, ExternalIdentity identity) {
        var account = currentAccount();
        if (!account.userId().equals(initiator)) throw new OAuthFailure(INVALID_INITIATOR);
        requireEnabled(identity);
        switch (account.linkStatus(identity)) {
            case ALREADY_LINKED -> { return; }
            case PROVIDER_TAKEN -> throw new OAuthFailure(PROVIDER_ALREADY_LINKED);
            case AVAILABLE -> {
                requireUnclaimed(identity);
                accounts.link(account.userId(), identity);
            }
        }
    }

    @Override
    public List<String> linkedProviders() {
        return currentAccount().providers();
    }

    @Override
    public void unlink(String provider) {
        var account = currentAccount();
        var linked = account.providers();
        if (!linked.contains(provider)) throw new OAuthFailure(NOT_LINKED);

        // Check provider readiness before taking any locks on this user's links.
        var failure = LAST_SIGN_IN_METHOD;
        for (var candidate : linked) {
            if (candidate.equals(provider)) continue;
            switch (providers.availability(candidate)) {
                case READY -> {
                    accounts.unlink(account.userId(), provider, candidate);
                    return;
                }
                case UNAVAILABLE -> failure = UNAVAILABLE;
                case DISABLED -> { }
            }
        }
        throw new OAuthFailure(failure);
    }

    private OAuthAccount currentAccount() {
        var user = session.userId().orElseThrow(() -> new OAuthFailure(AUTHENTICATION_REQUIRED));
        return accounts.find(user).filter(OAuthAccount::active)
                .orElseThrow(() -> new OAuthFailure(ACCOUNT_INELIGIBLE));
    }

    private void requireUnclaimed(ExternalIdentity identity) {
        if (accounts.findOwner(identity).isPresent()) throw new OAuthFailure(IDENTITY_IN_USE);
    }

    private void requireEnabled(ExternalIdentity identity) {
        if (!providers.enabled(identity.provider())) throw new OAuthFailure(ACCOUNT_INELIGIBLE);
    }
}
