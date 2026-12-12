package dev.justapie.kurumi.application.role.ports.in;

import dev.justapie.kurumi.domain.role.RoleId;

public interface RoleIdRepository {
    public RoleId generate();
}
