package dev.justapie.kurumi.infrastructure.adapter.user.in.cuid2.persistence;

import dev.justapie.kurumi.domain.user.User;
import dev.justapie.kurumi.domain.user.UserId;
import dev.justapie.kurumi.domain.user.UserState;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "users")
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Getter
@NoArgsConstructor
public class UserEntity {
    @EmbeddedId
    private UserId id;

    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    @Column
    private boolean suspended;

    @Enumerated(EnumType.ORDINAL)
    @Column
    private UserState state;

    @PrePersist
    private void onCreate() {
        this.createdAt = LocalDateTime.now();
        this.suspended = false;
        this.state = UserState.UNVERIFIED;
    }

    public static UserEntity fromDomain(User user) {
        return new UserEntity(user.id(), user.createdAt(), user.suspended(), user.state());
    }

    @SneakyThrows
    public User toDomain() {
        return User.builder()
                .id(this.id)
                .createdAt(this.createdAt)
                .suspended(this.suspended)
                .state(this.state)
                .build();
    }
}
