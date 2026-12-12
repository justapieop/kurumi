package dev.justapie.kurumi.application.user.ports.out;

import dev.justapie.kurumi.application.annotations.AllowAnonymous;
import dev.justapie.kurumi.domain.user.InvalidUserParameter;
import dev.justapie.kurumi.domain.user.User;

public interface CreateUserUseCase {
    @AllowAnonymous
    public User createNewUser() throws InvalidUserParameter;
}
