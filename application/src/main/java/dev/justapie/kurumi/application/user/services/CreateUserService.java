package dev.justapie.kurumi.application.user.services;

import dev.justapie.kurumi.application.user.ports.in.UserIdRepository;
import dev.justapie.kurumi.application.user.ports.in.UserRepository;
import dev.justapie.kurumi.application.user.ports.out.CreateUserUseCase;
import dev.justapie.kurumi.domain.user.User;
import dev.justapie.kurumi.domain.user.UserId;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.SneakyThrows;

@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class CreateUserService implements CreateUserUseCase {
    private final UserRepository userRepository;
    private final UserIdRepository userIdRepository;

    @SneakyThrows
    @Override
    public User createNewUser() {
        UserId id = this.userIdRepository.generate();
        User user = User.builder().id(id)
                .build();

        this.userRepository.save(user);

        return user;
    }
}
