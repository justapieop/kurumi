package dev.justapie.kurumi.application;

import dev.justapie.kurumi.application.role.services.CreateRoleService;
import dev.justapie.kurumi.application.user.services.CreateUserService;
import dev.justapie.kurumi.domain.role.*;
import dev.justapie.kurumi.domain.user.*;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CreationTest {
    @Test
    void savesOnlyValidRoles() throws Exception {
        var saved = new ArrayList<Role>();
        var service = new CreateRoleService(() -> new RoleId("role"), saved::add);
        assertThrows(InvalidRoleParameter.class, () -> service.createNewRole(" ", new BitSet(), true));
        var bits = new BitSet();
        bits.set(Permission.RoleRead.ordinal());
        var role = service.createNewRole("Reader", bits, false);
        assertEquals(List.of(role), saved);
        assertEquals(bits, role.permission());
        assertFalse(role.active());
    }

    @Test
    void savesInitializedUser() throws Exception {
        var saved = new ArrayList<User>();
        var service = new CreateUserService(saved::add, () -> new UserId("user"));
        var user = service.createNewUser();
        assertEquals(List.of(user), saved);
        assertEquals(UserState.UNVERIFIED, user.state());
        assertNotNull(user.createdAt());
    }
}
