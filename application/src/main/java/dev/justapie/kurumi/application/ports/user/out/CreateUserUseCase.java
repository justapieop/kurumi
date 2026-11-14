package dev.justapie.kurumi.application.ports.user.out;

import dev.justapie.kurumi.domain.user.User;

public interface CreateUserUseCase {
    User createNewUser();
}
