package dev.justapie.kurumi.infrastructure.auth;

import java.net.URI;
import java.util.Optional;

public interface LoginMethodProvider {
    String type();

    /** Empty when each database row supplies its own provider ID. */
    Optional<String> fixedId();

    default Optional<URI> callbackUrl(String id) {
        return Optional.empty();
    }
}
