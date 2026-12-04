package dev.justapie.kurumi.infrastructure.adapter.user.in.cuid2.persistence;

import dev.justapie.kurumi.application.user.ports.in.UserRepository;
import dev.justapie.kurumi.domain.user.User;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class JpaUserAdapter implements UserRepository {
    private final JpaUserRepository userRepository;

    @Override
    @Transactional
    public void save(User user) {
        this.userRepository.save(UserEntity.fromDomain(user));
    }
}
