package dev.justapie.kurumi.infrastructure.auth.oauth2;

import dev.justapie.kurumi.application.auth.ports.out.OAuthSession;
import dev.justapie.kurumi.domain.user.UserId;
import dev.justapie.kurumi.infrastructure.security.UseCaseAuthorization.KurumiPrincipal;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
final class SpringOAuthSession implements OAuthSession {
    private final AuthenticationTrustResolverImpl trust = new AuthenticationTrustResolverImpl();

    @Override
    public boolean authenticated() {
        return trust.isAuthenticated(SecurityContextHolder.getContext().getAuthentication());
    }

    @Override
    public Optional<UserId> userId() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (trust.isAuthenticated(auth) && auth.getPrincipal() instanceof KurumiPrincipal principal) {
            return principal.userId();
        }
        return Optional.empty();
    }
}
