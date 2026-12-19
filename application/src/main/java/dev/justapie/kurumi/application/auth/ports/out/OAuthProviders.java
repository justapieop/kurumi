package dev.justapie.kurumi.application.auth.ports.out;

public interface OAuthProviders {
    enum Availability { READY, DISABLED, UNAVAILABLE }

    boolean enabled(String provider);

    Availability availability(String provider);
}
