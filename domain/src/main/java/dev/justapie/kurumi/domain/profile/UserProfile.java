package dev.justapie.kurumi.domain.profile;

import dev.justapie.kurumi.domain.user.UserId;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Value;
import lombok.experimental.Accessors;

import java.time.LocalDateTime;

@Value
@Accessors(fluent = true)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class UserProfile {
    UserId userId;
    String username;
    String displayName;
    String avatarKey;
    LocalDateTime createdAt;

    private static UserProfile restore(UserId id, String username, String displayName, String avatarKey, LocalDateTime createdAt) throws InvalidProfileParameter {
        if (username.length() < 8 || !username.chars().allMatch(Character::isLetterOrDigit)) {
            throw new InvalidProfileParameter("UserProfile username must be at least 8 characters in length and must only contain combinations of letters and numbers");
        }

        if (displayName.isBlank() || displayName.length() > 32) {
            throw new InvalidProfileParameter("UserProfile displayName must be at most 32 characters in length");
        }

        return new UserProfile(id, username, displayName, avatarKey, createdAt);
    }

    public static UserProfile create(UserId id, String username, String displayName, String avatarKey, LocalDateTime createdAt) {
        return restore(id, username, displayName, avatarKey, createdAt);
    }

    public UserProfile setDisplayName(String newDisplayName) {
        return restore(this.userId, this.username, newDisplayName, this.avatarKey, this.createdAt);
    }
}
