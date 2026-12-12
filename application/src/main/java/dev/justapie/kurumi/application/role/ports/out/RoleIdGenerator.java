package dev.justapie.kurumi.application.role.ports.out;

import dev.justapie.kurumi.domain.role.RoleId;

public interface RoleIdGenerator {
    public RoleId generate();
}
