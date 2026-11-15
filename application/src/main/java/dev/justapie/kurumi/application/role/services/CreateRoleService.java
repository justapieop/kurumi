package dev.justapie.kurumi.application.role.services;

import dev.justapie.kurumi.application.role.ports.in.RoleIdRepository;
import dev.justapie.kurumi.application.role.ports.in.RoleRepository;
import dev.justapie.kurumi.application.role.ports.out.CreateRoleUseCase;
import dev.justapie.kurumi.domain.role.Role;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.SneakyThrows;

import java.util.BitSet;

@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class CreateRoleService implements CreateRoleUseCase {
    private final RoleIdRepository roleIdRepository;
    private final RoleRepository roleRepository;

    @Override
    @SneakyThrows
    public Role createNewRole(String name, BitSet permission, boolean active) {
        Role role = Role.builder()
                .id(this.roleIdRepository.generate())
                .name(name)
                .active(active)
                .permission(permission)
                .build();
        this.roleRepository.save(role);
        return role;
    }
}
