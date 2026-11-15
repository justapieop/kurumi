package dev.justapie.kurumi.domain.role;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.experimental.Accessors;

import java.time.LocalDateTime;
import java.util.BitSet;
import java.util.Set;

@Builder
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Data
@Accessors(fluent = true, makeFinal = true)
public class Role {
    private final RoleId id;

    private final String name;

    @Builder.Default
    private final LocalDateTime createdAt = LocalDateTime.now();

    @Builder.Default
    private final boolean active = true;

    @Builder.Default
    private final BitSet permission = new BitSet();

    public boolean hasPermission(Permission permission) {
        if (!this.active) {
            return false;
        }

        if (this.permission.get(0)) {
            return true;
        }

        Set<Permission> prereqs = permission.prerequisites();

        for (Permission p : prereqs) {
            if (!this.permission.get(p.ordinal())) {
                return false;
            }
        }

        return this.permission.get(permission.ordinal());
    }

    public static class RoleBuilder {
        public Role build() throws InvalidRoleParameter {
            Role role = new Role(this.id, this.name, this.createdAt$value, this.active$value, this.permission$value);

            if (role.id.value().isBlank()) {
                throw new InvalidRoleParameter("Role id must not be blank");
            }

            if (role.name.isBlank()) {
                throw new InvalidRoleParameter("Role name must not be blank");
            }

            return role;
        }
    }
}
