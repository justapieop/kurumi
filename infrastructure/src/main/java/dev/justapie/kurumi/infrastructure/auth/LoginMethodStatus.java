package dev.justapie.kurumi.infrastructure.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.jspecify.annotations.Nullable;

import java.time.LocalDateTime;

public record LoginMethodStatus(String id, boolean supported, boolean configured, boolean enabled,
                                @Nullable LocalDateTime createdAt) {
    @JsonProperty
    public boolean available() {
        return this.supported && this.configured && this.enabled;
    }
}
