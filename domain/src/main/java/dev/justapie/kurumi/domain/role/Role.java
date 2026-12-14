package dev.justapie.kurumi.domain.role;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Value;
import lombok.experimental.Accessors;

import java.time.LocalDateTime;
import java.util.*;

@Value
@Accessors(fluent = true)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class Role {
    RoleId id;
    String name;
    LocalDateTime createdAt;
    boolean active;
    BitSet permission;

    public static Role create(RoleId id, String name, BitSet permission, boolean active)
            throws InvalidRoleParameter {
        return restore(id, name, LocalDateTime.now(), active, permission);
    }

    public static Role restore(RoleId id, String name, LocalDateTime createdAt, boolean active,
                               BitSet permission) throws InvalidRoleParameter {
        if (id == null || id.value() == null || id.value().isBlank()) {
            throw new InvalidRoleParameter("Role id must not be blank");
        }
        if (name == null || name.isBlank()) {
            throw new InvalidRoleParameter("Role name must not be blank");
        }
        if (createdAt == null || permission == null) {
            throw new InvalidRoleParameter("Creation time and permissions are required");
        }
        return new Role(id, name, createdAt, active, (BitSet) permission.clone());
    }

    public BitSet permission() {
        return (BitSet) this.permission.clone();
    }

    public boolean hasPermission(Permission permission) {
        if (!this.active) {
            return false;
        }

        if (this.permission.get(Permission.Super.ordinal())) {
            return true;
        }

        Set<Permission> visited = EnumSet.noneOf(Permission.class);
        Deque<Permission> stack = new ArrayDeque<>();

        visited.add(permission);
        stack.push(permission);

        while (!stack.isEmpty()) {
            Permission current = stack.pop();

            if (!this.permission.get(current.ordinal())) {
                return false;
            }

            for (Permission prerequisite : current.prerequisites()) {
                if (visited.add(prerequisite)) {
                    stack.push(prerequisite);
                }
            }
        }

        return true;
    }
}
