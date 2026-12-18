package dev.justapie.kurumi.infrastructure.auth.oauth2;

import dev.justapie.kurumi.infrastructure.auth.LoginMethodRegistry;
import dev.justapie.kurumi.infrastructure.auth.providers.OAuth2Provider;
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
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequiredArgsConstructor
final class OAuth2LoginController {
    private final OAuth2Registrations registrations;
    private final OAuth2State attempts;
    private final OAuth2Http http;
    private final HttpSessionSecurityContextRepository contexts;

    @GetMapping("/auth/oauth2/authorize/{provider}")
    ResponseEntity<Void> authorize(@PathVariable String provider, HttpServletRequest request) {
        var client = this.registrations.load(provider);
        String state = OAuth2State.generate();
        var builder = authorization(client, state);
        OAuth2AuthorizationRequestCustomizers.withPkce().accept(builder);
        var authorization = builder.build();
        this.attempts.store(request.getSession().getId(), state, client,
                authorization.getAttribute(PkceParameterNames.CODE_VERIFIER));
        return reply(FOUND).location(URI.create(authorization.getAuthorizationRequestUri())).build();
    }

    @GetMapping(OAuth2Provider.CALLBACK_PATH)
    ResponseEntity<Void> callback(@PathVariable String provider, HttpServletRequest request,
                                  HttpServletResponse response) {
        var session = request.getSession(false);
        if (session == null || !LoginMethodRegistry.isValid(provider)) {
            throw new OAuth2LoginFailure(BAD_REQUEST);
        }
        var state = parameter(request, "state");
        var pending = this.attempts.consume(session.getId(), state, provider);
        if (request.getParameter("error") != null) throw new OAuth2LoginFailure(BAD_REQUEST);
        var code = parameter(request, "code");
        var client = this.registrations.load(provider);
        var verifier = OAuth2State.verifier(pending, client);
        var authorization = authorization(client, state)
                .attributes(values -> values.put(PkceParameterNames.CODE_VERIFIER, verifier)).build();
        var account = this.http.accountId(client, authorization, code);
        var user = this.registrations.linkedUser(provider, account);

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

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Void> unavailable() {
        return reply(SERVICE_UNAVAILABLE).build();
    }

    private static ResponseEntity.BodyBuilder reply(HttpStatus status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).header("Referrer-Policy", "no-referrer");
    }
}
