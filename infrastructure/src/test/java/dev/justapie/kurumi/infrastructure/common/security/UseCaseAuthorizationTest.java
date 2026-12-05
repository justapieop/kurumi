package dev.justapie.kurumi.infrastructure.common.security;

import dev.justapie.kurumi.application.annotations.AllowAnonymous;
import dev.justapie.kurumi.application.annotations.RequireAuthentication;
import dev.justapie.kurumi.application.annotations.RequirePermission;
import dev.justapie.kurumi.domain.role.Permission;
import dev.justapie.kurumi.domain.role.Role;
import dev.justapie.kurumi.domain.role.RoleId;
import org.junit.jupiter.api.Test;

import java.util.BitSet;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.justapie.kurumi.infrastructure.common.security.UseCaseAccessDeniedException.Reason.AUTHENTICATION_REQUIRED;
import static dev.justapie.kurumi.infrastructure.common.security.UseCaseAccessDeniedException.Reason.INSUFFICIENT_PERMISSION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class UseCaseAuthorizationTest {
    public interface PublicUseCase {
        @AllowAnonymous
        String execute();
    }

    public interface AuthenticatedUseCase {
        @RequireAuthentication
        String execute();
    }

    public interface ProtectedUseCase {
        @RequirePermission(Permission.Super)
        String execute();
    }

    public interface UnclassifiedUseCase {
        String execute();
    }

    private final UseCaseAuthorization authorization = new UseCaseAuthorization();

    @Test
    void anonymousCallsCanOnlyEnterPublicUseCases() {
        var publicUseCase = authorization.protect(PublicUseCase.class, () -> "public");
        var authenticated = authorization.protect(AuthenticatedUseCase.class, () -> "signed in");

        assertEquals("public", publicUseCase.execute());
        assertEquals(AUTHENTICATION_REQUIRED,
                assertThrows(UseCaseAccessDeniedException.class, authenticated::execute).reason());
        assertEquals("signed in", authorization.executeAsAuthenticated(Optional.empty(), authenticated::execute));
    }

    @Test
    void nestedProtectedCallsUseTheOuterCallerAndRejectBeforeDelegating() throws Exception {
        var calls = new AtomicInteger();
        var inner = authorization.protect(ProtectedUseCase.class, () -> {
            calls.incrementAndGet();
            return "created";
        });
        var outer = authorization.protect(PublicUseCase.class, inner::execute);

        assertEquals(AUTHENTICATION_REQUIRED,
                assertThrows(UseCaseAccessDeniedException.class, outer::execute).reason());
        assertEquals(INSUFFICIENT_PERMISSION, assertThrows(UseCaseAccessDeniedException.class,
                () -> authorization.executeAsAuthenticated(Optional.empty(), outer::execute)).reason());
        assertEquals(0, calls.get());

        var permissions = new BitSet();
        permissions.set(Permission.Super.ordinal());
        var role = Role.builder().id(new RoleId("admin")).name("Admin")
                .active(true).permission(permissions).build();

        assertEquals("created", authorization.executeAsAuthenticated(Optional.of(role), outer::execute));
        assertEquals(AUTHENTICATION_REQUIRED,
                assertThrows(UseCaseAccessDeniedException.class, outer::execute).reason());
        assertEquals(1, calls.get());
    }

    @Test
    void rejectsUseCasesWithNoDeclaredAccessPolicy() {
        assertThrows(IllegalArgumentException.class,
                () -> authorization.protect(UnclassifiedUseCase.class, () -> "unclassified"));
    }
}
