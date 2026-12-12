package dev.justapie.kurumi.application.user.ports.in;

import dev.justapie.kurumi.domain.user.User;

public interface UserRepository {
    public void save(User user);
}
