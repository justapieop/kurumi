package dev.justapie.kurumi.bootstrap;

import dev.justapie.kurumi.application.auth.ports.in.OAuthAccountUseCase;
import dev.justapie.kurumi.application.auth.services.OAuthAccountService;
import dev.justapie.kurumi.application.role.ports.in.CreateRoleUseCase;
import dev.justapie.kurumi.application.role.ports.out.RoleRepository;
import dev.justapie.kurumi.application.user.ports.out.UserRepository;
import dev.justapie.kurumi.domain.user.User;
import dev.justapie.kurumi.domain.user.UserId;
import dev.justapie.kurumi.domain.user.UserState;
import dev.justapie.kurumi.infrastructure.adapter.role.out.persistence.RoleEntity;
import dev.justapie.kurumi.infrastructure.adapter.user.out.persistence.UserEntity;
import jakarta.persistence.EntityManagerFactory;
import java.time.LocalDateTime;
import dev.justapie.kurumi.application.token.ports.in.SignTokenUseCase;
import dev.justapie.kurumi.domain.role.Permission;
import dev.justapie.kurumi.domain.role.Role;
import dev.justapie.kurumi.domain.role.RoleId;
import dev.justapie.kurumi.infrastructure.security.UseCaseAuthorization;
import com.nimbusds.jwt.SignedJWT;
import java.util.BitSet;
import java.util.Optional;
import dev.justapie.kurumi.infrastructure.security.UseCaseAccessDeniedException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public class MainTest {

    @LocalServerPort
    private int port;

    @Autowired
    private CreateRoleUseCase createRole;

    @Test
    void persistencePreservesDomainValues(@Autowired RoleRepository roles, @Autowired UserRepository users,
                                         @Autowired EntityManagerFactory factory) throws Exception {
        var timestamp = LocalDateTime.of(2024, 1, 2, 3, 4);
        var permissions = new BitSet();
        permissions.set(Permission.RoleRead.ordinal());
        var role = Role.restore(new RoleId("reader"), "Reader", timestamp, false, permissions);
        var user = User.restore(new UserId("suspended"), timestamp, UserState.SUSPENDED);
        roles.save(role);
        users.save(user);

        try (var reader = factory.createEntityManager()) {
            assertEquals(role, reader.find(RoleEntity.class, role.id()).toDomain());
            assertEquals(user, reader.find(UserEntity.class, user.id()).toDomain());
        }
    }

    @Test
    public void onlySuperMayIssueTokens(@Autowired SignTokenUseCase tokens, @Autowired UseCaseAuthorization authorization)
            throws Exception {
        assertThrows(UseCaseAccessDeniedException.class, () -> tokens.signToken("example"));
        assertThrows(UseCaseAccessDeniedException.class, () ->
                authorization.executeAsAuthenticated(Optional.empty(), () -> tokens.signToken("example")));
        var permissions = new BitSet();
        permissions.set(Permission.Super.ordinal());
        var role = Role.create(new RoleId("super"), "super", permissions, true);
        var compact = authorization.executeAsAuthenticated(Optional.of(role), () -> tokens.signToken("example"));
        assertEquals("example", SignedJWT.parse(compact).getJWTClaimsSet().getStringClaim("data"));
    }

    @Test
    void onlyTheProtectedOAuthPortIsExposed(@Autowired OAuthAccountUseCase accounts,
                                            @Autowired ApplicationContext context) {
        assertTrue(context.getBeansOfType(OAuthAccountService.class).isEmpty());
        var denial = assertThrows(UseCaseAccessDeniedException.class, accounts::linkedProviders);
        assertEquals(UseCaseAccessDeniedException.Reason.AUTHENTICATION_REQUIRED, denial.reason());
        accounts.requireRegistrationAllowed();
    }

    @Test
    public void registeredRoleUseCaseChecksSecurityBeforeInvokingItsService() {
        var denial = assertThrows(UseCaseAccessDeniedException.class,
                () -> this.createRole.createNewRole("Unexpected role", null, true));
        assertEquals(UseCaseAccessDeniedException.Reason.AUTHENTICATION_REQUIRED, denial.reason());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness"})
    public void healthEndpointsAreUp(String path) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + this.port + path))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();

            var response = client.send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("\"status\":\"UP\""), response.body());
        }
    }
}
