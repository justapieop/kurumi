package dev.justapie.kurumi.application.role.ports.out;

import dev.justapie.kurumi.domain.role.Role;

import java.util.BitSet;

public interface CreateRoleUseCase {
    Role createNewRole(String name, BitSet permission, boolean active);
}
