package dev.justapie.kurumi.infrastructure.auth.oauth2;

import org.springframework.http.HttpStatus;

final class OAuth2LoginFailure extends RuntimeException {
    final HttpStatus status;

    OAuth2LoginFailure(HttpStatus status) {
        super("OAuth login failed");
        this.status = status;
    }
}
