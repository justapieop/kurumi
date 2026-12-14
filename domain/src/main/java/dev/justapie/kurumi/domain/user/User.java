package dev.justapie.kurumi.domain.user;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Value;
import lombok.experimental.Accessors;

import java.time.LocalDateTime;

@Value
@Accessors(fluent = true)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class User {
    UserId id;
    LocalDateTime createdAt;
    UserState state;

    public static User create(UserId id) throws InvalidUserParameter {
        return restore(id, LocalDateTime.now(), UserState.UNVERIFIED);
    }

    public static User restore(UserId id, LocalDateTime createdAt, UserState state) throws InvalidUserParameter {
        if (id == null || id.value() == null || id.value().isBlank()) {
            throw new InvalidUserParameter("User id must not be blank");
        }
        if (createdAt == null || state == null) {
            throw new InvalidUserParameter("Creation time and state are required");
        }
        return new User(id, createdAt, state);
    }

    public boolean suspended() {
        return this.state == UserState.SUSPENDED;
    }

    public User setState(UserState newState) throws InvalidUserParameter {
        return restore(this.id, this.createdAt, newState);
    }
}
