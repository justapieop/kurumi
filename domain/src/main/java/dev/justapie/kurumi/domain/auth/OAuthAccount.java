package dev.justapie.kurumi.domain.auth;

import dev.justapie.kurumi.domain.user.UserId;
import dev.justapie.kurumi.domain.user.UserState;

import java.util.List;
import java.util.Objects;

/** The sign-in state and linked identities of one Kurumi user. */
public record OAuthAccount(UserId userId, UserState state, List<ExternalIdentity> identities) {
    public enum LinkStatus { AVAILABLE, ALREADY_LINKED, PROVIDER_TAKEN }

    public OAuthAccount {
        Objects.requireNonNull(userId);
        Objects.requireNonNull(state);
        identities = List.copyOf(identities);
        if (identities.stream().map(ExternalIdentity::provider).distinct().count() != identities.size()) {
            throw new IllegalArgumentException("Only one account per provider is allowed");
        }
    }

    public boolean active() {
        return state == UserState.ACTIVE;
    }

    public LinkStatus linkStatus(ExternalIdentity identity) {
        for (var linked : identities) {
            if (linked.equals(identity)) return LinkStatus.ALREADY_LINKED;
            if (linked.provider().equals(identity.provider())) return LinkStatus.PROVIDER_TAKEN;
        }
        return LinkStatus.AVAILABLE;
    }

    public List<String> providers() {
        return identities.stream().map(ExternalIdentity::provider).sorted().toList();
    }
}
