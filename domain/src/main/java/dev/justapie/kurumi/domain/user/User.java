package dev.justapie.kurumi.domain.user;

import lombok.*;
import lombok.experimental.Accessors;

import java.time.LocalDateTime;

@Builder
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Data
@Accessors(fluent = true, makeFinal = true)
public final class User {
    private final UserId id;

    @Builder.Default
    private final LocalDateTime createdAt = LocalDateTime.now();

    @Builder.Default
    private final boolean suspended = false;

    @Builder.Default
    private final UserState state = UserState.UNVERIFIED;

    public User setState(UserState newState) throws InvalidUserParameter {
        return User.builder().id(this.id)
                .createdAt(this.createdAt)
                .suspended(this.suspended)
                .state(newState)
                .build();
    }

    public static class UserBuilder {
        public User build() throws InvalidUserParameter {
            User user = new User(this.id, this.createdAt$value, this.suspended$value, this.state$value);

            if (user.id.value().isBlank()) {
                throw new InvalidUserParameter("User id must not be blank");
            }

            return user;
        }
    }
}
