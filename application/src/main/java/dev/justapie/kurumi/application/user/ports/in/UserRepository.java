package dev.justapie.kurumi.application.user.ports.in;

import dev.justapie.kurumi.domain.user.User;

public interface UserRepository {
    void save(User user);
}
