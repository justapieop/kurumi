package dev.justapie.kurumi.infrastructure.auth.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import java.util.List;
import java.util.Optional;

public interface JpaLoginMethodRepository extends Repository<LoginMethodEntity, String> {
    Optional<LoginMethodEntity> findByIdAndEnabledTrue(String id);

    List<LoginMethodEntity> findByEnabledTrue();

    @Query("SELECT m FROM LoginMethodEntity m ORDER BY m.id")
    List<LoginMethodEntity> findAllMethods();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM LoginMethodEntity m ORDER BY m.id")
    List<LoginMethodEntity> findAllForUpdate();
}
