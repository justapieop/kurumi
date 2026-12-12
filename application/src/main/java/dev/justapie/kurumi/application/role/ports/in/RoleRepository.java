package dev.justapie.kurumi.application.role.ports.in;

import dev.justapie.kurumi.domain.role.Role;

public interface RoleRepository {
    public void save(Role role);
}
