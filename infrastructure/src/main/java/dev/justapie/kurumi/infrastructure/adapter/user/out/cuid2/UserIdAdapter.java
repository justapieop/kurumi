package dev.justapie.kurumi.infrastructure.adapter.user.out.cuid2;

import dev.justapie.kurumi.application.user.ports.in.UserIdRepository;
import dev.justapie.kurumi.domain.user.UserId;
import io.github.thibaultmeyer.cuid.CUID;
import org.springframework.stereotype.Repository;

@Repository
public class UserIdAdapter implements UserIdRepository {
    @Override
    public UserId generate() {
        return new UserId(CUID.randomCUID2().toString());
    }
}
