package dev.justapie.kurumi.application.user.ports.out;

import dev.justapie.kurumi.domain.user.User;

public interface UserRepository {
    public void save(User user);
}
