package dev.justapie.kurumi.application.user.ports.out;

import dev.justapie.kurumi.domain.user.User;

public interface CreateUserUseCase {
    User createNewUser();
}
