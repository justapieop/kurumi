package dev.justapie.kurumi.infrastructure.adapter.role.out.persistence;

import dev.justapie.kurumi.domain.role.RoleId;
import org.springframework.data.jpa.repository.JpaRepository;

public interface JpaRoleRepository extends JpaRepository<RoleEntity, RoleId> {
}
