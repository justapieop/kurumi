package dev.justapie.kurumi.infrastructure.auth.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import java.util.List;
import java.util.Set;

public interface JpaLoginMethodRepository extends Repository<LoginMethodEntity, String> {
    boolean existsByIdAndEnabledTrue(String id);

    @Query("SELECT m.id FROM LoginMethodEntity m WHERE m.enabled = true")
    Set<String> findEnabledMethods();

    @Query("SELECT m FROM LoginMethodEntity m ORDER BY m.id")
    List<LoginMethodEntity> findAllMethods();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM LoginMethodEntity m ORDER BY m.id")
    List<LoginMethodEntity> findAllForUpdate();
}
