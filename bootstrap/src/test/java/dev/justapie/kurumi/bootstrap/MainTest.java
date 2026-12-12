package dev.justapie.kurumi.bootstrap;

import dev.justapie.kurumi.application.role.ports.out.CreateRoleUseCase;
import dev.justapie.kurumi.application.token.ports.out.SignTokenUseCase;
import dev.justapie.kurumi.domain.role.Permission;
import dev.justapie.kurumi.domain.role.Role;
import dev.justapie.kurumi.domain.role.RoleId;
import dev.justapie.kurumi.infrastructure.common.security.UseCaseAuthorization;
import com.nimbusds.jwt.SignedJWT;
import java.util.BitSet;
import java.util.Optional;
import dev.justapie.kurumi.infrastructure.common.security.UseCaseAccessDeniedException;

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
    public void onlySuperMayIssueTokens(@Autowired SignTokenUseCase tokens, @Autowired UseCaseAuthorization authorization)
            throws Exception {
        assertThrows(UseCaseAccessDeniedException.class, () -> tokens.signToken("example"));
        assertThrows(UseCaseAccessDeniedException.class, () ->
                authorization.executeAsAuthenticated(Optional.empty(), () -> tokens.signToken("example")));
        var permissions = new BitSet();
        permissions.set(Permission.Super.ordinal());
        var role = Role.builder().id(new RoleId("super")).name("super").active(true).permission(permissions).build();
        var compact = authorization.executeAsAuthenticated(Optional.of(role), () -> tokens.signToken("example"));
        assertEquals("example", SignedJWT.parse(compact).getJWTClaimsSet().getStringClaim("data"));
    }

    @Test
    public void registeredRoleUseCaseChecksSecurityBeforeInvokingItsService() {
        var denial = assertThrows(UseCaseAccessDeniedException.class,
                () -> createRole.createNewRole("Unexpected role", null, true));
        assertEquals(UseCaseAccessDeniedException.Reason.AUTHENTICATION_REQUIRED, denial.reason());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness"})
    public void healthEndpointsAreUp(String path) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();

            var response = client.send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("\"status\":\"UP\""), response.body());
        }
    }
}
