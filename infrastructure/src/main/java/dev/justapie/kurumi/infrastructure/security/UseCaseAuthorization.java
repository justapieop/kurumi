package dev.justapie.kurumi.infrastructure.security;

import dev.justapie.kurumi.application.annotations.AllowAnonymous;
import dev.justapie.kurumi.application.annotations.RequireAuthentication;
import dev.justapie.kurumi.application.annotations.RequirePermission;
import dev.justapie.kurumi.domain.role.Permission;
import dev.justapie.kurumi.domain.role.Role;
import dev.justapie.kurumi.domain.user.UserId;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.Advisor;
import org.springframework.aop.Pointcut;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authentication.AuthenticationTrustResolver;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.authorization.method.AuthorizationManagerBeforeMethodInterceptor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticatedPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static dev.justapie.kurumi.infrastructure.security.UseCaseAccessDeniedException.Reason.AUTHENTICATION_REQUIRED;
import static dev.justapie.kurumi.infrastructure.security.UseCaseAccessDeniedException.Reason.INSUFFICIENT_PERMISSION;

@Slf4j(topic = "kurumi.audit.authorization")
@RequiredArgsConstructor
public final class UseCaseAuthorization {
    private static final AuthorizationDecision GRANTED = new AuthorizationDecision(true);
    private static final AuthorizationDecision DENIED = new AuthorizationDecision(false);
    private final AuthenticationTrustResolver trustResolver = new AuthenticationTrustResolverImpl();
    private final Advisor transactionAdvisor;

    public <T, X extends Throwable> T executeAsAuthenticated(
            Optional<Role> role, ScopedValue.CallableOp<T, X> operation) throws X {
        var previous = SecurityContextHolder.getContext();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new KurumiPrincipal(role), null, List.of()));
        SecurityContextHolder.setContext(context);
        try {
            return operation.call();
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    public <T> T protect(Class<T> port, T delegate) {
        if (!port.isInterface() || !Modifier.isPublic(port.getModifiers()) || !port.isInstance(delegate)) {
            throw new IllegalArgumentException("Expected a public use-case interface and its implementation");
        }

        Map<Method, AccessPolicy> policies = new HashMap<>();
        for (Method method : port.getMethods()) {
            if (Modifier.isStatic(method.getModifiers())) {
                continue;
            }
            policies.put(method, AccessPolicy.from(method));
        }

        AuthorizationManager<MethodInvocation> manager = (authentication, invocation) -> {
            Method method = invocation.getMethod();
            if (method.getDeclaringClass() == Object.class) {
                return GRANTED;
            }
            AccessPolicy policy = policies.get(method);
            var decision = policy == null ? DENIED : this.authorize(authentication, policy);
            if (!decision.isGranted()) {
                var reason = decision instanceof UseCaseAccessDeniedException denied
                        ? denied.reason().name() : "MISSING_POLICY";
                log.info("Access denied for {}.{} ({})", port.getSimpleName(), method.getName(), reason);
            } else {
                log.debug("Access granted for {}.{}", port.getSimpleName(), method.getName());
            }
            return decision;
        };
        var proxy = new ProxyFactory();
        proxy.setInterfaces(port);
        proxy.setTarget(delegate);
        proxy.setOpaque(true);
        proxy.addAdvisor(new AuthorizationManagerBeforeMethodInterceptor(Pointcut.TRUE, manager));
        proxy.addAdvisor(this.transactionAdvisor);
        return port.cast(proxy.getProxy(port.getClassLoader()));
    }

    private AuthorizationResult authorize(Supplier<? extends Authentication> authentication, AccessPolicy policy) {
        if (policy.allowAnonymous()) {
            return GRANTED;
        }
        Authentication caller;
        try {
            caller = authentication.get();
        } catch (AuthenticationCredentialsNotFoundException exception) {
            return new UseCaseAccessDeniedException(AUTHENTICATION_REQUIRED);
        }
        if (!this.trustResolver.isAuthenticated(caller)) {
            return new UseCaseAccessDeniedException(AUTHENTICATION_REQUIRED);
        }

        for (Permission permission : policy.permissions()) {
            if (!(caller.getPrincipal() instanceof KurumiPrincipal principal)
                    || !principal.hasPermission(permission)) {
                return new UseCaseAccessDeniedException(INSUFFICIENT_PERMISSION);
            }
        }
        return GRANTED;
    }

    private record AccessPolicy(boolean allowAnonymous, Permission[] permissions) {
        private static AccessPolicy from(Method method) {
            boolean anonymous = method.isAnnotationPresent(AllowAnonymous.class);
            boolean authenticated = method.isAnnotationPresent(RequireAuthentication.class);
            RequirePermission required = method.getAnnotation(RequirePermission.class);
            int policyCount = (anonymous ? 1 : 0) + (authenticated ? 1 : 0) + (required != null ? 1 : 0);
            if (policyCount != 1) {
                throw new IllegalArgumentException("Declare exactly one access policy on " + method);
            }

            Permission[] permissions = required == null ? new Permission[0] : required.value();
            if (required != null && permissions.length == 0) {
                throw new IllegalArgumentException("Declare at least one permission on " + method);
            }
            return new AccessPolicy(anonymous, permissions);
        }
    }

    @RequiredArgsConstructor(access = lombok.AccessLevel.PRIVATE)
    public static final class KurumiPrincipal implements AuthenticatedPrincipal {
        @NonNull private final Optional<Role> role;
        private final Optional<UserId> userId;
        private final Map<Permission, Boolean> decisions = new EnumMap<>(Permission.class);

        public KurumiPrincipal(Optional<Role> role) {
            this(role, Optional.empty());
        }

        public KurumiPrincipal(UserId user) {
            this(Optional.empty(), Optional.of(user));
        }

        public Optional<UserId> userId() {
            return this.userId;
        }

        @Override
        public String getName() {
            return this.userId.map(UserId::value).orElse("authenticated");
        }

        private synchronized boolean hasPermission(Permission permission) {
            return this.decisions.computeIfAbsent(permission,
                    required -> this.role.filter(value -> value.hasPermission(required)).isPresent());
        }
    }
}
