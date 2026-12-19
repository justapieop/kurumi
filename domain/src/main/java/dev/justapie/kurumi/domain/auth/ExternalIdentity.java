package dev.justapie.kurumi.domain.auth;

public record ExternalIdentity(String provider, String accountId) {
    public ExternalIdentity {
        if (provider == null || provider.isBlank() || accountId == null || accountId.isBlank()
                || accountId.length() > 255) {
            throw new IllegalArgumentException("Invalid external identity");
        }
    }

    @Override
    public String toString() {
        return "ExternalIdentity[provider=" + provider + ", accountId=redacted]";
    }
}
