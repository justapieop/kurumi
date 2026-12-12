package dev.justapie.kurumi.application.user.ports.out;

import dev.justapie.kurumi.domain.user.UserId;

public interface UserIdGenerator {
    public UserId generate();
}
