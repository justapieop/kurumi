package dev.justapie.kurumi.domain.role;

import java.util.Set;

public enum Permission {
    Super,
    RoleRead,
    RoleCreate,
    RoleDelete,
    RoleModify;

    public Set<Permission> prerequisites() {
        return switch (this) {
            case Super -> Set.of();
            case RoleCreate, RoleDelete, RoleModify -> Set.of(RoleRead);
            default -> Set.of();
        };
    }
}
