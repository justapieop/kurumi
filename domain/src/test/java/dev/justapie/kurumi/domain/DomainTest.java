package dev.justapie.kurumi.domain;

import dev.justapie.kurumi.domain.role.*;
import dev.justapie.kurumi.domain.user.*;
import org.junit.jupiter.api.Test;

import java.util.BitSet;

import static org.junit.jupiter.api.Assertions.*;

class DomainTest {
    @Test
    void permissionsAreSnapshots() throws Exception {
        var bits = new BitSet();
        bits.set(Permission.RoleRead.ordinal());
        var role = Role.create(new RoleId("reader"), "Reader", bits, true);
        bits.set(Permission.Super.ordinal());
        role.permission().clear();
        assertNotNull(role.createdAt());
        assertTrue(role.hasPermission(Permission.RoleRead));
        assertFalse(role.hasPermission(Permission.Super));
    }

    @Test
    void suspensionFollowsStateAndPreservesCreationTime() throws Exception {
        var user = User.create(new UserId("user"));
        assertEquals(UserState.UNVERIFIED, user.state());
        assertNotNull(user.createdAt());
        var suspended = user.setState(UserState.SUSPENDED);
        assertTrue(suspended.suspended());
        assertFalse(user.suspended());
        var active = suspended.setState(UserState.ACTIVE);
        assertFalse(active.suspended());
        assertEquals(user.createdAt(), active.createdAt());
        assertThrows(InvalidUserParameter.class, () -> user.setState(null));
    }

    @Test
    void rejectsInvalidInputs() {
        assertThrows(InvalidUserParameter.class, () -> User.create(new UserId(" ")));
        assertThrows(InvalidRoleParameter.class, () -> Role.create(null, "role", new BitSet(), true));
        assertThrows(InvalidRoleParameter.class, () -> Role.create(new RoleId("id"), "role", null, true));
    }
}
