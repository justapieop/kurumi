package dev.justapie.kurumi.infrastructure.adapter.role.out.persistence;

import dev.justapie.kurumi.domain.role.InvalidRoleParameter;
import dev.justapie.kurumi.domain.role.Role;
import dev.justapie.kurumi.domain.role.RoleId;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;
import java.util.BitSet;

@Entity
@Table(name = "roles")
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Getter
@NoArgsConstructor
public class RoleEntity {
    @EmbeddedId
    private RoleId id;

    @Column
    private String name;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column
    private boolean active;

    @Column
    private BitSet permission;

    public Role toDomain() throws InvalidRoleParameter {
        return Role.restore(this.id, this.name, this.createdAt, this.active, this.permission);
    }

    public static RoleEntity fromDomain(Role role) {
        return new RoleEntity(role.id(), role.name(), role.createdAt(), role.active(), role.permission());
    }
}
