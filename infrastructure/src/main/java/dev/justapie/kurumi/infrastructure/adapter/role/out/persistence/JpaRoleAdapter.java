package dev.justapie.kurumi.infrastructure.adapter.role.out.persistence;

import dev.justapie.kurumi.application.role.ports.out.RoleRepository;
import dev.justapie.kurumi.domain.role.Role;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class JpaRoleAdapter implements RoleRepository {
    private final JpaRoleRepository roleRepository;

    @Override
    @Transactional
    public void save(Role role) {
        this.roleRepository.save(RoleEntity.fromDomain(role));
    }
}
