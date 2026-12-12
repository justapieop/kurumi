package dev.justapie.kurumi.infrastructure.adapter.user.out.persistence;

import dev.justapie.kurumi.domain.user.UserId;
import org.springframework.data.jpa.repository.JpaRepository;

public interface JpaUserRepository extends JpaRepository<UserEntity, UserId> {
}
