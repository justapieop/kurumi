package dev.justapie.kurumi.infrastructure.adapter.user.in.cuid2.persistence;

import dev.justapie.kurumi.domain.user.UserId;
import org.springframework.data.jpa.repository.JpaRepository;

public interface JpaUserRepository extends JpaRepository<UserEntity, UserId> {
}
