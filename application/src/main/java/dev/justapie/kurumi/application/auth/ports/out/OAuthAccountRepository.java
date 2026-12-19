package dev.justapie.kurumi.application.auth.ports.out;

import dev.justapie.kurumi.domain.auth.ExternalIdentity;
import dev.justapie.kurumi.domain.auth.OAuthAccount;
import dev.justapie.kurumi.domain.user.User;
import dev.justapie.kurumi.domain.user.UserId;

import java.util.Optional;

public interface OAuthAccountRepository {
    Optional<OAuthAccount> find(UserId user);

    /** Read the owner only while this OAuth provider is enabled. */
    Optional<OAuthAccount> findOwner(ExternalIdentity identity);

    /** Create both records atomically or leave both unchanged. */
    void register(User user, ExternalIdentity identity);

    /** Never replace an existing link, including one created concurrently. */
    void link(UserId user, ExternalIdentity identity);

    /** Recheck the alternative under a lock before removing the selected link. */
    void unlink(UserId user, String provider, String alternative);
}
