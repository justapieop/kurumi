package dev.justapie.kurumi.application.auth.ports.out;

import dev.justapie.kurumi.domain.auth.ExternalIdentity;
import dev.justapie.kurumi.domain.auth.OAuthAccount;
import dev.justapie.kurumi.domain.user.User;
import dev.justapie.kurumi.domain.user.UserId;

import java.util.Optional;

public interface OAuthAccountRepository {
    Optional<OAuthAccount> find(UserId user);

    Optional<OAuthAccount> findOwner(ExternalIdentity identity);

    void register(User user, ExternalIdentity identity);

    void link(UserId user, ExternalIdentity identity);

    void unlink(UserId user, String provider, String alternative);
}
