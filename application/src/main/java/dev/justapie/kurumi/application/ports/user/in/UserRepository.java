package dev.justapie.kurumi.application.ports.user.in;

import dev.justapie.kurumi.domain.user.User;

public interface UserRepository {
    void save(User user);
}
