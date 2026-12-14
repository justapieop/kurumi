package dev.justapie.kurumi.application.user.services;

import dev.justapie.kurumi.application.user.ports.out.UserIdGenerator;
import dev.justapie.kurumi.application.user.ports.out.UserRepository;
import dev.justapie.kurumi.application.user.ports.in.CreateUserUseCase;
import dev.justapie.kurumi.domain.user.InvalidUserParameter;
import dev.justapie.kurumi.domain.user.User;
import lombok.AllArgsConstructor;

@AllArgsConstructor
public class CreateUserService implements CreateUserUseCase {
    private final UserRepository userRepository;
    private final UserIdGenerator userIdGenerator;

    @Override
    public User createNewUser() throws InvalidUserParameter {
        User user = User.create(this.userIdGenerator.generate());
        this.userRepository.save(user);
        return user;
    }
}
