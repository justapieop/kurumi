package dev.justapie.kurumi.application.auth.ports.in;

import dev.justapie.kurumi.application.annotations.AllowAnonymous;
import dev.justapie.kurumi.application.annotations.RequireAuthentication;
import dev.justapie.kurumi.domain.auth.ExternalIdentity;
import dev.justapie.kurumi.domain.user.UserId;
import dev.justapie.kurumi.domain.user.UserState;

import java.util.List;

/** Identity arguments must come from a completed provider exchange. */
public interface OAuthAccountUseCase {
    @AllowAnonymous
    UserId signIn(ExternalIdentity identity);

    @AllowAnonymous
    void requireRegistrationAllowed();

    @AllowAnonymous
    UserState register(ExternalIdentity identity);

    @RequireAuthentication
    UserId requireActiveUser();

    @RequireAuthentication
    void link(UserId initiator, ExternalIdentity identity);

    @RequireAuthentication
    List<String> linkedProviders();

    @RequireAuthentication
    void unlink(String provider);
}
