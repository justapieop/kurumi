package dev.justapie.kurumi.application.user.ports.in;

import dev.justapie.kurumi.domain.user.UserId;

public interface UserIdRepository {
    public UserId generate();
}
