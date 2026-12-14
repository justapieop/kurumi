package dev.justapie.kurumi.infrastructure.adapter.user.out.persistence;

import dev.justapie.kurumi.domain.user.InvalidUserParameter;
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

    public static UserEntity fromDomain(User user) {
        return new UserEntity(user.id(), user.createdAt(), user.suspended(), user.state());
    }

    public User toDomain() throws InvalidUserParameter {
        // Preserve suspensions in legacy rows even when the two columns disagree.
        return User.restore(this.id, this.createdAt, this.suspended ? UserState.SUSPENDED : this.state);
    }
}
