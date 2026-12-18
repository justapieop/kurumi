package dev.justapie.kurumi.infrastructure.auth.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Entity
@Table(name = "login_methods")
@Getter
@NoArgsConstructor
public class LoginMethodEntity {
    @Id
    private String id;

    @Column(nullable = false, length = 16, updatable = false)
    private String type;

    @Setter
    @Column(nullable = false)
    private boolean enabled;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;
}
