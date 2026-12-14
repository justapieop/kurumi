package dev.justapie.kurumi.infrastructure.common.openbao;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.scheduling.annotation.Scheduled;

@Slf4j
@RequiredArgsConstructor
@Accessors(fluent = true)
public final class SecretIdRotation {
    private final RotatingDataSource database;
    private final OpenBaoSessions sessions;
    private Instant nextRefresh = Instant.MIN;
    private volatile @Nullable FailureWindow failures;
    @Getter(AccessLevel.PACKAGE) private volatile @Nullable Lifetime lastIssued;

    record Lifetime(Instant warningAt, Instant expiresAt) {}

    boolean failed() {
        return this.failures != null;
    }

    @Scheduled(fixedDelayString = "${kurumi.rotation.poll-interval:5s}")
    public synchronized void refresh() {
        Path file = this.sessions.secretFile();
        if (file == null || this.sessions.clock().instant().isBefore(this.nextRefresh)) return;
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Expected a regular SecretID file");
            }
            var start = this.sessions.clock().instant();
            var data = this.database.withSession(this::issue);
            var secret = OpenBaoSessions.required(data, "secret_id");
            var ttl = lifetime(data);
            var deadline = start.plus(ttl.dividedBy(2));
            var expiresAt = start.plus(ttl);
            if (!deadline.isAfter(this.sessions.clock().instant())) {
                throw new IllegalStateException("Insufficient SecretID lifetime");
            }
            replace(file.toAbsolutePath(), secret);
            this.nextRefresh = deadline;
            this.lastIssued = new Lifetime(expiresAt.minus(ttl.dividedBy(4)), expiresAt);
            if (this.failures != null) {
                this.failures.recovered(this.sessions.clock().instant(), log, "OpenBao SecretID rotation");
                this.failures = null;
            }
            log.info("Rotated OpenBao SecretID, next refresh due at {}", deadline);
        } catch (IOException | RuntimeException failure) {
            this.failures = FailureWindow.record(this.failures, this.sessions.clock().instant(), log, "OpenBao SecretID rotation",
                    "Keeping the previous file and retrying on the next poll");
        }
    }

    private Map<String, Object> issue(OpenBaoSessions.Session session) {
        var roleName = session.roleName();
        if (roleName == null || !roleName.matches("[a-zA-Z0-9_-][a-zA-Z0-9_.-]*")) {
            throw new IllegalStateException("Missing or invalid OpenBao login metadata role_name");
        }
        var rolePath = "auth/approle/role/" + roleName;
        var vault = session.vault();
        // Avoid repeatedly creating unusable or non-expiring credentials on a misconfigured role.
        var role = vault.read(rolePath);
        if (role == null) throw new IllegalStateException("Missing AppRole configuration");
        lifetime(role.getRequiredData());
        var response = vault.write(rolePath + "/secret-id", Map.of());
        if (response == null) throw new IllegalStateException("Missing SecretID response");
        return response.getRequiredData();
    }

    private static Duration lifetime(Map<String, Object> data) {
        if (!(data.get("secret_id_ttl") instanceof Number ttl) || ttl.longValue() <= 0
                || !(data.get("secret_id_num_uses") instanceof Number uses)
                || (uses.longValue() != 0 && uses.longValue() < 3)) {
            throw new IllegalStateException("Expected a reusable SecretID with a positive TTL");
        }
        return Duration.ofSeconds(ttl.longValue());
    }

    private static void replace(Path target, String secret) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), ".kurumi-", ".tmp");
        try {
            var acl = Files.getFileAttributeView(temp, AclFileAttributeView.class);
            if (acl != null) {
                var owner = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(acl.getOwner())
                        .setPermissions(AclEntryPermission.values()).build();
                acl.setAcl(java.util.List.of(owner));
            } else {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            }
            Files.writeString(temp, secret);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
