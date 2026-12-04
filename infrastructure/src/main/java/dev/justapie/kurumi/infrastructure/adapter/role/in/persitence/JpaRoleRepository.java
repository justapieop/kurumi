package dev.justapie.kurumi.infrastructure.adapter.role.in.persitence;

import dev.justapie.kurumi.domain.role.RoleId;
import org.springframework.data.jpa.repository.JpaRepository;

public interface JpaRoleRepository extends JpaRepository<RoleEntity, RoleId> {
}
