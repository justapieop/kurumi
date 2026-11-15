package dev.justapie.kurumi.domain.role;

import java.util.Set;

public enum Permission {
    Super;

    public Set<Permission> prerequisites() {
        return switch (this) { // TODO: Expand this later
            default -> Set.of();
        };
    }
}
