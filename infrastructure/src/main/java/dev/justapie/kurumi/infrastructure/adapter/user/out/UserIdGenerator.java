package dev.justapie.kurumi.infrastructure.adapter.user.out;

import dev.justapie.kurumi.application.ports.user.in.UserIdRepository;
import dev.justapie.kurumi.domain.user.UserId;
import io.github.thibaultmeyer.cuid.CUID;
import org.springframework.stereotype.Repository;

@Repository
public class UserIdGenerator implements UserIdRepository {
    @Override
    public UserId generate() {
        return new UserId(CUID.randomCUID2().toString());
    }
}
