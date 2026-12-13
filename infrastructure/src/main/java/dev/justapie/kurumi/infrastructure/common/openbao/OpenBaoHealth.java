package dev.justapie.kurumi.infrastructure.common.openbao;

import java.util.LinkedHashMap;
import org.springframework.boot.health.contributor.CompositeHealthContributor;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("prod")
public class OpenBaoHealth {
    @Bean
    public CompositeHealthContributor openBaoCredentials(OpenBaoSessions sessions, SecretIdRotation rotation) {
        // Probes only observe local state. Never take a refresh lock or consume a login or lease.
        var checks = new LinkedHashMap<String, HealthIndicator>();
        checks.put("authentication", () -> sessions.authenticationFailed() ? Health.down().build() : Health.up().build());
        if (sessions.secretFile() != null) {
            checks.put("secretIdRotation", () -> {
                if (rotation.failed()) return Health.down().build();
                return rotation.lastIssued() == null ? Health.unknown().build() : Health.up().build();
            });
            checks.put("secretIdExpiration", () -> {
                var lifetime = rotation.lastIssued();
                if (lifetime == null) return Health.unknown().build();
                var now = sessions.clock().instant();
                if (!now.isBefore(lifetime.expiresAt())) return Health.down().build();
                if (!now.isBefore(lifetime.warningAt())) return Health.status("EXPIRING").build();
                return Health.up().build();
            });
        }
        return CompositeHealthContributor.fromMap(checks);
    }
}
