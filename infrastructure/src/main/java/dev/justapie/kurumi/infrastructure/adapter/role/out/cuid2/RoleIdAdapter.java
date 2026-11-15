package dev.justapie.kurumi.infrastructure.adapter.role.out.cuid2;

import dev.justapie.kurumi.application.role.ports.in.RoleIdRepository;
import dev.justapie.kurumi.domain.role.RoleId;
import io.github.thibaultmeyer.cuid.CUID;
import org.springframework.stereotype.Repository;

@Repository
public class RoleIdAdapter implements RoleIdRepository {
    @Override
    public RoleId generate() {
        return new RoleId(CUID.randomCUID2().toString());
    }
}
