package dev.justapie.kurumi.application.ports.user.in;

import dev.justapie.kurumi.domain.user.UserId;

public interface UserIdRepository {
    UserId generate();
}
