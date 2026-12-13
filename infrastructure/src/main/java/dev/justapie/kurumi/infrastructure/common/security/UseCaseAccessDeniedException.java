package dev.justapie.kurumi.infrastructure.common.security;

import lombok.Getter;
import lombok.experimental.Accessors;
import org.springframework.security.authorization.AuthorizationDeniedException;

@Accessors(fluent = true)
public final class UseCaseAccessDeniedException extends AuthorizationDeniedException {
    public enum Reason {
        AUTHENTICATION_REQUIRED,
        INSUFFICIENT_PERMISSION
    }

    @Getter private final Reason reason;

    public UseCaseAccessDeniedException(Reason reason) {
        super(reason == Reason.AUTHENTICATION_REQUIRED
                ? "Authentication is required"
                : "The caller lacks a required permission");
        this.reason = reason;
    }
}
