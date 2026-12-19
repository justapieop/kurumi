package dev.justapie.kurumi.infrastructure.auth.oauth2;

import dev.justapie.kurumi.application.auth.OAuthFailure;
import dev.justapie.kurumi.application.auth.ports.in.OAuthAccountUseCase;
import dev.justapie.kurumi.domain.user.UserId;
import dev.justapie.kurumi.domain.user.UserState;
import dev.justapie.kurumi.infrastructure.auth.LoginMethodRegistry;
import dev.justapie.kurumi.infrastructure.auth.oauth2.OAuth2State.Flow;
import dev.justapie.kurumi.infrastructure.auth.providers.OAuth2Provider;
import dev.justapie.kurumi.infrastructure.security.UseCaseAccessDeniedException;
import dev.justapie.kurumi.infrastructure.security.UseCaseAuthorization.KurumiPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.PkceParameterNames;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;
import java.util.Optional;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequiredArgsConstructor
final class OAuth2LoginController {
    record Registration(UserState state) {}

    private final OAuth2Registrations registrations;
    private final OAuthAccountUseCase accounts;
    private final OAuth2State attempts;
    private final OAuth2Http http;
    private final HttpSessionSecurityContextRepository contexts;

    @GetMapping("/auth/oauth2/authorize/{provider}")
    ResponseEntity<Void> authorize(@PathVariable String provider, HttpServletRequest request) {
        return begin(this.registrations.load(provider), request, Flow.LOGIN, Optional.empty());
    }

    @PostMapping("/auth/oauth2/register/{provider}")
    ResponseEntity<Void> register(@PathVariable String provider, HttpServletRequest request,
                                  @RequestHeader(value = "Origin", required = false) String origin) {
        this.accounts.requireRegistrationAllowed();
        this.registrations.requireSameOrigin(origin);
        return begin(this.registrations.load(provider), request, Flow.REGISTER, Optional.empty());
    }

    @PostMapping("/auth/oauth2/link/{provider}")
    ResponseEntity<Void> link(@PathVariable String provider, HttpServletRequest request,
                              @RequestHeader(value = "Origin", required = false) String origin) {
        var user = this.accounts.requireActiveUser();
        this.registrations.requireSameOrigin(origin);
        return begin(this.registrations.load(provider), request, Flow.LINK, Optional.of(user));
    }

    @GetMapping("/auth/oauth2/links")
    ResponseEntity<List<String>> links() {
        return reply(OK).body(this.accounts.linkedProviders());
    }

    @PostMapping("/auth/oauth2/unlink/{provider}")
    ResponseEntity<Void> unlink(@PathVariable String provider,
                                @RequestHeader(value = "Origin", required = false) String origin) {
        this.accounts.requireActiveUser();
        this.registrations.requireSameOrigin(origin);
        if (!LoginMethodRegistry.isValid(provider)) throw new OAuth2LoginFailure(NOT_FOUND);
        this.accounts.unlink(provider);
        return reply(NO_CONTENT).build();
    }

    private ResponseEntity<Void> begin(ClientRegistration client, HttpServletRequest request,
                                       Flow flow, Optional<UserId> linkTo) {
        String state = OAuth2State.generate();
        var builder = authorization(client, state);
        OAuth2AuthorizationRequestCustomizers.withPkce().accept(builder);
        var authorization = builder.build();
        this.attempts.store(request.getSession().getId(), state, client,
                authorization.getAttribute(PkceParameterNames.CODE_VERIFIER), flow, linkTo);
        return reply(flow == Flow.LOGIN ? FOUND : SEE_OTHER)
                .location(URI.create(authorization.getAuthorizationRequestUri())).build();
    }

    @GetMapping(OAuth2Provider.CALLBACK_PATH)
    ResponseEntity<?> callback(@PathVariable String provider, HttpServletRequest request,
                               HttpServletResponse response) {
        var session = request.getSession(false);
        if (session == null || !LoginMethodRegistry.isValid(provider)) {
            throw new OAuth2LoginFailure(BAD_REQUEST);
        }
        var state = parameter(request, "state");
        var pending = this.attempts.consume(session.getId(), state, provider);
        if (request.getParameter("error") != null) throw new OAuth2LoginFailure(BAD_REQUEST);
        var code = parameter(request, "code");
        if (pending.flow() == Flow.REGISTER) this.accounts.requireRegistrationAllowed();
        Optional<UserId> linkTo = pending.flow() == Flow.LINK ? Optional.of(this.accounts.requireActiveUser()) : Optional.empty();
        var client = this.registrations.load(provider);
        var verifier = pending.verifier(client, linkTo);
        var authorization = authorization(client, state)
                .attributes(values -> values.put(PkceParameterNames.CODE_VERIFIER, verifier)).build();
        var identity = this.http.exchange(client, authorization, code);
        return switch (pending.flow()) {
            case REGISTER -> reply(CREATED).body(new Registration(this.accounts.register(identity)));
            case LINK -> {
                this.accounts.link(linkTo.orElseThrow(), identity);
                yield reply(NO_CONTENT).build();
            }
            case LOGIN -> signIn(this.accounts.signIn(identity), request, response);
        };
    }

    private ResponseEntity<Void> signIn(UserId user, HttpServletRequest request, HttpServletResponse response) {
        request.changeSessionId();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new KurumiPrincipal(user), null, List.of()));
        this.contexts.saveContext(context, request, response);
        return reply(NO_CONTENT).build();
    }

    private static OAuth2AuthorizationRequest.Builder authorization(ClientRegistration client, String state) {
        return OAuth2AuthorizationRequest.authorizationCode().clientId(client.getClientId())
                .authorizationUri(client.getProviderDetails().getAuthorizationUri())
                .redirectUri(client.getRedirectUri()).scopes(client.getScopes()).state(state);
    }

    private static String parameter(HttpServletRequest request, String key) {
        String[] values = request.getParameterValues(key);
        if (values == null || values.length != 1 || values[0].isBlank()) {
            throw new OAuth2LoginFailure(BAD_REQUEST);
        }
        return values[0];
    }

    @ExceptionHandler(OAuth2LoginFailure.class)
    ResponseEntity<Void> rejected(OAuth2LoginFailure failure) {
        return reply(failure.status).build();
    }

    @ExceptionHandler(UseCaseAccessDeniedException.class)
    ResponseEntity<Void> denied(UseCaseAccessDeniedException failure) {
        return reply(switch (failure.reason()) {
            case AUTHENTICATION_REQUIRED -> UNAUTHORIZED;
            case INSUFFICIENT_PERMISSION -> FORBIDDEN;
        }).build();
    }

    @ExceptionHandler(OAuthFailure.class)
    ResponseEntity<Void> rejected(OAuthFailure failure) {
        return reply(switch (failure.reason()) {
            case AUTHENTICATION_REQUIRED -> UNAUTHORIZED;
            case INVALID_INITIATOR -> BAD_REQUEST;
            case ACCOUNT_INELIGIBLE -> FORBIDDEN;
            case PROVIDER_DISABLED, NOT_LINKED -> NOT_FOUND;
            case ALREADY_SIGNED_IN, IDENTITY_IN_USE, PROVIDER_ALREADY_LINKED, LAST_SIGN_IN_METHOD -> CONFLICT;
            case UNAVAILABLE -> SERVICE_UNAVAILABLE;
        }).build();
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Void> unavailable() {
        return reply(SERVICE_UNAVAILABLE).build();
    }

    private static ResponseEntity.BodyBuilder reply(HttpStatus status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).header("Referrer-Policy", "no-referrer");
    }
}
