package dev.justapie.kurumi.application.role.ports.out;

import dev.justapie.kurumi.application.annotations.RequirePermission;
import dev.justapie.kurumi.domain.role.InvalidRoleParameter;
import dev.justapie.kurumi.domain.role.Role;
import dev.justapie.kurumi.domain.role.Permission;

import java.util.BitSet;

public interface CreateRoleUseCase {
    @RequirePermission(Permission.RoleCreate)
    public Role createNewRole(String name, BitSet permission, boolean active) throws InvalidRoleParameter;
}
