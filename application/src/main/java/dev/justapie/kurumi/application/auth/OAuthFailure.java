package dev.justapie.kurumi.application.auth;

public final class OAuthFailure extends RuntimeException {
    public enum Reason {
        AUTHENTICATION_REQUIRED, ALREADY_SIGNED_IN, ACCOUNT_INELIGIBLE, INVALID_INITIATOR,
        IDENTITY_IN_USE, PROVIDER_ALREADY_LINKED, PROVIDER_DISABLED, NOT_LINKED,
        LAST_SIGN_IN_METHOD, UNAVAILABLE
    }

    private final Reason reason;

    public OAuthFailure(Reason reason) {
        super(reason.name());
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
