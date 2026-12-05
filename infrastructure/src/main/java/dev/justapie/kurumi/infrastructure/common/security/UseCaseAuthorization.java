package dev.justapie.kurumi.infrastructure.common.security;

import dev.justapie.kurumi.application.annotations.AllowAnonymous;
import dev.justapie.kurumi.application.annotations.RequireAuthentication;
import dev.justapie.kurumi.application.annotations.RequirePermission;
import dev.justapie.kurumi.domain.role.Permission;
import dev.justapie.kurumi.domain.role.Role;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static dev.justapie.kurumi.infrastructure.common.security.UseCaseAccessDeniedException.Reason.AUTHENTICATION_REQUIRED;
import static dev.justapie.kurumi.infrastructure.common.security.UseCaseAccessDeniedException.Reason.INSUFFICIENT_PERMISSION;

public final class UseCaseAuthorization {
    private final ScopedValue<CallerAccess> currentCaller = ScopedValue.newInstance();

    /**
     * Trusted entry adapters call this after authenticating the caller and resolving their role.
     * An empty role represents an authenticated caller without an assigned role.
     * Permission decisions are reused until the operation exits.
     */
    public <T, X extends Throwable> T executeAsAuthenticated(
            Optional<Role> role, ScopedValue.CallableOp<T, X> operation) throws X {
        return ScopedValue.where(currentCaller, new CallerAccess(Objects.requireNonNull(role)))
                .call(operation);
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

        Object proxy = Proxy.newProxyInstance(port.getClassLoader(), new Class<?>[]{port},
                (instance, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "equals" -> instance == args[0];
                            case "hashCode" -> System.identityHashCode(instance);
                            default -> "Guarded " + port.getName();
                        };
                    }
                    authorize(Objects.requireNonNull(policies.get(method)));
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException exception) {
                        throw exception.getCause();
                    }
                });
        return port.cast(proxy);
    }

    private void authorize(AccessPolicy policy) {
        if (policy.allowAnonymous()) {
            return;
        }
        if (!currentCaller.isBound()) {
            throw new UseCaseAccessDeniedException(AUTHENTICATION_REQUIRED);
        }

        CallerAccess caller = currentCaller.get();
        for (Permission permission : policy.permissions()) {
            if (!caller.hasPermission(permission)) {
                throw new UseCaseAccessDeniedException(INSUFFICIENT_PERMISSION);
            }
        }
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

    private static final class CallerAccess {
        private final Optional<Role> role;
        private final Map<Permission, Boolean> decisions = new EnumMap<>(Permission.class);

        private CallerAccess(Optional<Role> role) {
            this.role = role;
        }

        private synchronized boolean hasPermission(Permission permission) {
            return decisions.computeIfAbsent(permission,
                    required -> role.filter(value -> value.hasPermission(required)).isPresent());
        }
    }
}
