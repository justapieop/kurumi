package dev.justapie.kurumi.infrastructure.security;

import dev.justapie.kurumi.infrastructure.CaptureServiceLogs;

import dev.justapie.kurumi.application.annotations.AllowAnonymous;
import dev.justapie.kurumi.application.annotations.RequireAuthentication;
import dev.justapie.kurumi.application.annotations.RequirePermission;
import dev.justapie.kurumi.domain.role.Permission;
import dev.justapie.kurumi.domain.role.Role;
import dev.justapie.kurumi.domain.role.RoleId;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.RegexPatternTypeFilter;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.ClassUtils;

import java.lang.reflect.Proxy;
import java.util.BitSet;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static dev.justapie.kurumi.infrastructure.security.UseCaseAccessDeniedException.Reason.AUTHENTICATION_REQUIRED;
import static dev.justapie.kurumi.infrastructure.security.UseCaseAccessDeniedException.Reason.INSUFFICIENT_PERMISSION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class UseCaseAuthorizationTest {
    public interface SensitiveOperation {
        @RequirePermission(Permission.Super)
        String execute(String input);
    }

    @Test
    @CaptureServiceLogs
    void denialLogContainsOnlyUseCaseAndReason(CapturedOutput output) {
        var operation = this.authorization.protect(SensitiveOperation.class, input -> input);
        var authentication = UsernamePasswordAuthenticationToken.authenticated(
                "private-principal", "private-password", AuthorityUtils.NO_AUTHORITIES);
        SecurityContextHolder.getContext().setAuthentication(authentication);
        assertThrows(UseCaseAccessDeniedException.class, () -> operation.execute("private-argument"));
        assertTrue(output.getAll().contains("Access denied for SensitiveOperation.execute (INSUFFICIENT_PERMISSION)"));
        assertFalse(output.getAll().contains("private-"));
    }

    public interface PublicUseCase {
        @AllowAnonymous
        public String execute();
    }

    public interface AuthenticatedUseCase {
        @RequireAuthentication
        public String execute();
    }

    public interface ProtectedUseCase {
        @RequirePermission(Permission.Super)
        public String execute();
    }

    public interface UnclassifiedUseCase {
        public String execute();
    }

    public interface ConflictingUseCase {
        @AllowAnonymous
        @RequireAuthentication
        public String execute();
    }

    public interface EmptyPermissionsUseCase {
        @RequirePermission({})
        public String execute();
    }

    public interface MultiPermissionUseCase {
        @RequirePermission({Permission.RoleCreate, Permission.RoleDelete})
        public String execute();
    }

    private final UseCaseAuthorization authorization = new UseCaseAuthorization(
            new DefaultPointcutAdvisor((MethodInterceptor) invocation -> invocation.proceed()));

    @AfterEach
    public void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    public void anonymousCallsCanOnlyEnterPublicUseCases() {
        var publicUseCase = this.authorization.protect(PublicUseCase.class, () -> "public");
        var authenticated = this.authorization.protect(AuthenticatedUseCase.class, () -> "signed in");

        assertEquals("public", publicUseCase.execute());
        assertEquals(AUTHENTICATION_REQUIRED,
                assertThrows(UseCaseAccessDeniedException.class, authenticated::execute).reason());
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new AnonymousAuthenticationToken(
                "test", "anonymous", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        SecurityContextHolder.setContext(context);
        assertEquals(AUTHENTICATION_REQUIRED,
                assertThrows(UseCaseAccessDeniedException.class, authenticated::execute).reason());

        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new UseCaseAuthorization.KurumiPrincipal(Optional.empty()), null, AuthorityUtils.NO_AUTHORITIES));
        assertEquals("signed in", authenticated.execute());
    }

    @Test
    public void nestedProtectedCallsUseTheOuterCallerAndRejectBeforeDelegating() throws Exception {
        var calls = new AtomicInteger();
        var inner = this.authorization.protect(ProtectedUseCase.class, () -> {
            calls.incrementAndGet();
            return "created";
        });
        var outer = this.authorization.protect(PublicUseCase.class, inner::execute);

        assertEquals(AUTHENTICATION_REQUIRED,
                assertThrows(UseCaseAccessDeniedException.class, outer::execute).reason());
        assertEquals(INSUFFICIENT_PERMISSION, assertThrows(UseCaseAccessDeniedException.class,
                () -> this.authorization.executeAsAuthenticated(Optional.empty(), outer::execute)).reason());
        assertEquals(0, calls.get());

        var permissions = new BitSet();
        permissions.set(Permission.Super.ordinal());
        var role = Role.create(new RoleId("admin"), "Admin", permissions, true);

        assertEquals("created", this.authorization.executeAsAuthenticated(Optional.of(role), outer::execute));
        assertEquals(AUTHENTICATION_REQUIRED,
                assertThrows(UseCaseAccessDeniedException.class, outer::execute).reason());
        assertEquals(1, calls.get());
    }

    @Test
    public void rejectsInvalidAccessPolicies() {
        assertThrows(IllegalArgumentException.class,
                () -> this.authorization.protect(UnclassifiedUseCase.class, () -> "unclassified"));
        assertThrows(IllegalArgumentException.class,
                () -> this.authorization.protect(ConflictingUseCase.class, () -> "conflicting"));
        assertThrows(IllegalArgumentException.class,
                () -> this.authorization.protect(EmptyPermissionsUseCase.class, () -> "empty"));
    }

    @Test
    public void missingAccessPolicyPreventsContextStartup() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(UnclassifiedUseCase.class,
                    () -> this.authorization.protect(UnclassifiedUseCase.class, () -> "unclassified"));

            var failure = assertThrows(BeanCreationException.class, context::refresh);
            assertEquals(IllegalArgumentException.class, failure.getMostSpecificCause().getClass());
        }
    }

    @Test
    public void checksEveryPermissionAndItsPrerequisites() throws Exception {
        var useCase = this.authorization.protect(MultiPermissionUseCase.class, () -> "authorized");
        var withoutPrerequisite = this.role(true, Permission.RoleCreate, Permission.RoleDelete);
        var missingPermission = this.role(true, Permission.RoleRead, Permission.RoleCreate);
        var inactiveAdmin = this.role(false, Permission.Super);
        var allowed = this.role(true, Permission.RoleRead, Permission.RoleCreate, Permission.RoleDelete);

        for (Role role : new Role[]{withoutPrerequisite, missingPermission, inactiveAdmin}) {
            assertEquals(INSUFFICIENT_PERMISSION, assertThrows(UseCaseAccessDeniedException.class,
                    () -> this.authorization.executeAsAuthenticated(Optional.of(role), useCase::execute)).reason());
        }
        assertEquals("authorized", this.authorization.executeAsAuthenticated(Optional.of(allowed), useCase::execute));
    }

    @TestFactory
    public Stream<DynamicTest> everyApplicationUseCaseDeclaresAnExplicitAccessPolicy() {
        var scanner = new ClassPathScanningCandidateComponentProvider(false) {
            @Override
            protected boolean isCandidateComponent(AnnotatedBeanDefinition bean) {
                return bean.getMetadata().isIndependent() && bean.getMetadata().isInterface();
            }
        };
        scanner.addIncludeFilter(new RegexPatternTypeFilter(Pattern.compile(".*\\.ports\\.in\\..+")));
        var ports = scanner.findCandidateComponents("dev.justapie.kurumi.application");
        assertFalse(ports.isEmpty(), "No application use-case interfaces were discovered");

        return ports.stream().map(port -> DynamicTest.dynamicTest(port.getBeanClassName(), () ->
                this.validatePort(ClassUtils.resolveClassName(port.getBeanClassName(), this.getClass().getClassLoader()))));
    }

    private <T> void validatePort(Class<T> port) {
        var delegate = Proxy.newProxyInstance(port.getClassLoader(), new Class<?>[]{port},
                (proxy, method, args) -> {
                    throw new AssertionError("Validation must not invoke the use case");
                });
        this.authorization.protect(port, port.cast(delegate));
    }

    private Role role(boolean active, Permission... permissions) throws Exception {
        var bits = new BitSet();
        for (Permission permission : permissions) {
            bits.set(permission.ordinal());
        }
        return Role.create(new RoleId("role"), "Test role", bits, active);
    }
}
