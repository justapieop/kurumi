package dev.justapie.kurumi.infrastructure.auth;

import lombok.Getter;
import lombok.experimental.Accessors;

@Accessors(fluent = true)
public final class LoginMethodException extends RuntimeException {
    public enum Reason {
        INVALID_IDENTIFIER,
        UNKNOWN_METHOD,
        UNCONFIGURED_METHOD,
        UNSUPPORTED_METHOD,
        LAST_AVAILABLE_METHOD
    }

    @Getter private final Reason reason;

    public LoginMethodException(Reason reason) {
        super(reason.name());
        this.reason = reason;
    }
}
