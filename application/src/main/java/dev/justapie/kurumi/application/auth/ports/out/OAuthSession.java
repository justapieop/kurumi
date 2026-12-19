package dev.justapie.kurumi.application.auth.ports.out;

import dev.justapie.kurumi.domain.user.UserId;

import java.util.Optional;

public interface OAuthSession {
    boolean authenticated();

    // An authenticated service principal may have no Kurumi user ID.
    Optional<UserId> userId();
}
