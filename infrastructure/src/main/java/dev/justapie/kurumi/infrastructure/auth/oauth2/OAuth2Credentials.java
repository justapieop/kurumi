package dev.justapie.kurumi.infrastructure.auth.oauth2;

public record OAuth2Credentials(String clientId, String clientSecret) {
    @FunctionalInterface
    public interface Source {
        OAuth2Credentials load(String provider);
    }

    public OAuth2Credentials {
        if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
            throw new IllegalArgumentException("Incomplete OAuth client credentials");
        }
    }

    @Override
    public String toString() {
        return "OAuth2Credentials[redacted]";
    }
}
