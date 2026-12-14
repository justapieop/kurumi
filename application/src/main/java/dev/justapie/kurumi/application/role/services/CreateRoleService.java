package dev.justapie.kurumi.application.role.services;

import dev.justapie.kurumi.application.role.ports.out.RoleIdGenerator;
import dev.justapie.kurumi.application.role.ports.out.RoleRepository;
import dev.justapie.kurumi.application.role.ports.in.CreateRoleUseCase;
import dev.justapie.kurumi.domain.role.InvalidRoleParameter;
import dev.justapie.kurumi.domain.role.Role;
import lombok.AllArgsConstructor;

import java.util.BitSet;

@AllArgsConstructor
public class CreateRoleService implements CreateRoleUseCase {
    private final RoleIdGenerator roleIdGenerator;
    private final RoleRepository roleRepository;

    @Override
    public Role createNewRole(String name, BitSet permission, boolean active) throws InvalidRoleParameter {
        Role role = Role.create(this.roleIdGenerator.generate(), name, permission, active);
        this.roleRepository.save(role);
        return role;
    }
}
