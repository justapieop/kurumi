package dev.justapie.kurumi.infrastructure.common.security;

public final class UseCaseAccessDeniedException extends RuntimeException {
    public enum Reason {
        AUTHENTICATION_REQUIRED,
        INSUFFICIENT_PERMISSION
    }

    private final Reason reason;

    UseCaseAccessDeniedException(Reason reason) {
        super(reason == Reason.AUTHENTICATION_REQUIRED
                ? "Authentication is required"
                : "The caller lacks a required permission");
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
