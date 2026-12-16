package dev.justapie.kurumi.infrastructure.auth.web;

import dev.justapie.kurumi.infrastructure.auth.LoginMethodAccess;
import dev.justapie.kurumi.infrastructure.auth.LoginMethodException;
import dev.justapie.kurumi.infrastructure.auth.LoginMethodStatus;
import dev.justapie.kurumi.infrastructure.security.UseCaseAccessDeniedException;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.util.Collection;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api")
public class LoginMethodController {
    private final LoginMethodAccess access;

    public record Methods<T>(Collection<T> methods) {}

    @GetMapping("/auth/methods")
    public ResponseEntity<Methods<String>> available() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Methods<>(this.access.getAvailableMethods()));
    }

    @GetMapping("/admin/auth/methods")
    public ResponseEntity<Methods<LoginMethodStatus>> methods() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Methods<>(this.access.getMethods()));
    }

    @PutMapping(path = "/admin/auth/methods/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(NO_CONTENT)
    public void setEnabled(@PathVariable String id, @RequestBody JsonNode body) {
        if (!body.isObject() || body.size() != 1 || !body.path("enabled").isBoolean()) {
            throw new ResponseStatusException(BAD_REQUEST, "Expected a single boolean field named enabled");
        }
        this.access.setEnabled(id, body.path("enabled").booleanValue());
    }

    @ExceptionHandler(UseCaseAccessDeniedException.class)
    ProblemDetail denied(UseCaseAccessDeniedException exception) {
        HttpStatus status = switch (exception.reason()) {
            case AUTHENTICATION_REQUIRED -> UNAUTHORIZED;
            case INSUFFICIENT_PERMISSION -> FORBIDDEN;
        };
        return ProblemDetail.forStatus(status);
    }

    @ExceptionHandler(LoginMethodException.class)
    ProblemDetail rejected(LoginMethodException exception) {
        return switch (exception.reason()) {
            case INVALID_IDENTIFIER -> ProblemDetail.forStatusAndDetail(BAD_REQUEST, "Invalid login method identifier");
            case UNKNOWN_METHOD -> ProblemDetail.forStatusAndDetail(NOT_FOUND, "Unknown login method");
            case UNCONFIGURED_METHOD -> ProblemDetail.forStatusAndDetail(CONFLICT, "Login method is not configured");
            case UNSUPPORTED_METHOD -> ProblemDetail.forStatusAndDetail(CONFLICT, "Login method has no provider");
            case LAST_AVAILABLE_METHOD -> ProblemDetail.forStatusAndDetail(CONFLICT,
                    "Cannot disable the last available login method");
        };
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ProblemDetail unavailable() {
        return ProblemDetail.forStatusAndDetail(SERVICE_UNAVAILABLE, "Login method settings are unavailable");
    }
}
