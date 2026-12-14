package dev.justapie.kurumi.infrastructure.common.openbao;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(classes = OpenBaoHealthTest.Fixture.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.health.defaults.enabled=false")
@ActiveProfiles("prod")
class OpenBaoHealthTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(OpenBaoHealth.class)
    static class Fixture {
        @Bean
        OpenBaoSessions sessions() {
            var sessions = mock(OpenBaoSessions.class);
            when(sessions.secretFile()).thenReturn(Path.of("private-secret-id"));
            when(sessions.clock()).thenReturn(mock(Clock.class));
            return sessions;
        }

        @Bean
        SecretIdRotation rotation() {
            return mock(SecretIdRotation.class);
        }
    }

    @LocalServerPort int port;
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void reportsFailuresAndExpirationWithoutChangingProbes(@Autowired OpenBaoSessions sessions,
            @Autowired SecretIdRotation rotation) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var initial = this.get(client, "/openbao", 200);
            assertEquals("UNKNOWN", component(initial, "secretIdExpiration"));
            assertEquals("UNKNOWN", component(initial, "secretIdRotation"));

            when(sessions.authenticationFailed()).thenReturn(true);
            when(rotation.failed()).thenReturn(true);
            var failure = this.get(client, "/openbao", 503);
            assertEquals("DOWN", component(failure, "authentication"));
            assertEquals("DOWN", component(failure, "secretIdRotation"));
            assertEquals("UP", this.get(client, "/liveness", 200).path("status").asString());
            assertEquals("UP", this.get(client, "/readiness", 200).path("status").asString());
            assertFalse(this.get(client, "", 503).has("components"));

            when(sessions.authenticationFailed()).thenReturn(false);
            when(rotation.failed()).thenReturn(false);
            when(rotation.lastIssued()).thenReturn(new SecretIdRotation.Lifetime(
                    Instant.EPOCH.plusSeconds(450), Instant.EPOCH.plusSeconds(600)));
            when(sessions.clock().instant()).thenReturn(Instant.EPOCH.plusSeconds(449));
            assertEquals("UP", this.get(client, "/openbao", 200).path("status").asString());
            when(sessions.clock().instant()).thenReturn(Instant.EPOCH.plusSeconds(450));
            var warning = this.get(client, "/openbao", 200);
            assertEquals("EXPIRING", component(warning, "secretIdExpiration"));
            assertEquals("EXPIRING", warning.path("status").asString());
            when(sessions.clock().instant()).thenReturn(Instant.EPOCH.plusSeconds(600));
            assertEquals("DOWN", component(this.get(client, "/openbao", 503), "secretIdExpiration"));
            verify(sessions, never()).login();
            verify(rotation, never()).refresh();
        }
    }

    private static String component(JsonNode response, String name) {
        return response.at("/components/openBaoCredentials/components/" + name + "/status").asString();
    }

    private JsonNode get(HttpClient client, String suffix, int expectedStatus) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + this.port + "/actuator/health" + suffix)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(expectedStatus, response.statusCode(), response.body());
        assertFalse(response.body().contains("private-secret-id"));
        assertFalse(response.body().contains("\"details\""));
        return this.mapper.readTree(response.body());
    }
}
