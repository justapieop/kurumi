package dev.justapie.kurumi.application.auth.ports.out;

import dev.justapie.kurumi.domain.user.UserId;

import java.util.Optional;

public interface OAuthSession {
    boolean authenticated();

    Optional<UserId> userId();
}
