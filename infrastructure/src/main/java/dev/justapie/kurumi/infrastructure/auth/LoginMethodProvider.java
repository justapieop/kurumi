package dev.justapie.kurumi.infrastructure.auth;

import java.net.URI;
import java.util.Optional;

public interface LoginMethodProvider {
    String type();

    Optional<String> fixedId();

    default Optional<URI> callbackUrl(String id) {
        return Optional.empty();
    }
}
