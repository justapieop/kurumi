package dev.justapie.kurumi.infrastructure.auth;

import dev.justapie.kurumi.application.role.ports.out.RoleIdGenerator;
import dev.justapie.kurumi.application.role.ports.out.RoleRepository;
import dev.justapie.kurumi.application.token.ports.out.TokenSigner;
import dev.justapie.kurumi.application.user.ports.out.UserIdGenerator;
import dev.justapie.kurumi.application.user.ports.out.UserRepository;
import dev.justapie.kurumi.domain.role.Permission;
import dev.justapie.kurumi.domain.role.Role;
import dev.justapie.kurumi.domain.role.RoleId;
import dev.justapie.kurumi.infrastructure.CaptureServiceLogs;
import dev.justapie.kurumi.infrastructure.auth.persistence.JpaLoginMethodRepository;
import dev.justapie.kurumi.infrastructure.auth.persistence.LoginMethodEntity;
import dev.justapie.kurumi.infrastructure.auth.providers.PasswordProvider;
import dev.justapie.kurumi.infrastructure.auth.web.LoginMethodController;
import dev.justapie.kurumi.infrastructure.common.config.UseCaseConfiguration;
import dev.justapie.kurumi.infrastructure.security.UseCaseAccessDeniedException;
import dev.justapie.kurumi.infrastructure.security.UseCaseAuthorization;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.web.context.WebApplicationContext;

import java.util.BitSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes = LoginMethodIntegrationTest.Fixture.class, properties = {
        "spring.datasource.url=jdbc:h2:mem:login_methods;MODE=PostgreSQL",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ActiveProfiles("test")
@MockitoBean(types = {RoleIdGenerator.class, RoleRepository.class, UserIdGenerator.class, UserRepository.class, TokenSigner.class})
class LoginMethodIntegrationTest {
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = LoginMethodEntity.class)
    @EnableJpaRepositories(basePackageClasses = JpaLoginMethodRepository.class)
    @Import({UseCaseConfiguration.class, LoginMethodConfiguration.class, LoginMethodRegistry.class,
            PasswordProvider.class, LoginMethodController.class})
    static class Fixture {}

    private static final String PUBLIC = "/api/auth/methods";
    private static final String ADMIN = "/api/admin/auth/methods";
    private static final String CHANGE = "Login method password enabled=true";

    @Autowired private LoginMethodAccess access;
    @Autowired private UseCaseAuthorization authorization;
    @Autowired private JdbcTemplate jdbc;
    private MockMvc mvc;
    private Role admin;

    @BeforeEach
    void setUp(@Autowired WebApplicationContext context) throws Exception {
        this.mvc = MockMvcBuilders.webAppContextSetup(context).build();
        this.admin = role(Permission.Super, true);
        this.jdbc.update("DELETE FROM login_methods");
        this.insert("password", false);
        assertTrue(context.getBeansOfType(LoginMethodManager.class).isEmpty());
    }

    private static Role role(Permission permission, boolean active) throws Exception {
        var permissions = new BitSet();
        permissions.set(permission.ordinal());
        return Role.create(new RoleId("test"), "Test", permissions, active);
    }

    private void insert(String id, boolean enabled) {
        this.jdbc.update("INSERT INTO login_methods (id, enabled, created_at) VALUES (?, ?, CURRENT_TIMESTAMP)", id, enabled);
    }

    private int update(String id, String body) throws Exception {
        return this.mvc.perform(put(ADMIN + "/{id}", id).contentType("application/json").content(body))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void onlyAnActiveSuperCanReadSettingsOrWriteThroughEitherBoundary() throws Exception {
        this.mvc.perform(get(ADMIN)).andExpect(status().isUnauthorized());
        assertEquals(401, this.update("password", "{\"enabled\":true}"));
        assertThrows(UseCaseAccessDeniedException.class, this.access::getMethods);
        assertThrows(UseCaseAccessDeniedException.class, () -> this.access.setEnabled("password", true));

        for (var role : List.of(role(Permission.RoleModify, true), role(Permission.Super, false))) {
            this.authorization.executeAsAuthenticated(Optional.of(role), () -> {
                this.mvc.perform(get(ADMIN)).andExpect(status().isForbidden());
                assertEquals(403, this.update("password", "{\"enabled\":true}"));
                assertThrows(UseCaseAccessDeniedException.class, () -> this.access.setEnabled("password", true));
                return null;
            });
        }
        assertFalse(this.access.isEnabled("password"));
    }

    @Test
    @CaptureServiceLogs
    void enablingPasswordIsGlobalIdempotentAndCannotLockEveryoneOut(CapturedOutput output) throws Exception {
        this.insert("retired", true);
        this.mvc.perform(get(PUBLIC)).andExpect(status().isOk()).andExpect(jsonPath("$.methods").isEmpty());
        assertFalse(this.access.isEnabled("retired"));

        this.authorization.executeAsAuthenticated(Optional.of(this.admin), () -> {
            assertEquals(204, this.update("password", "{\"enabled\":true}"));
            assertEquals(204, this.update("password", "{\"enabled\":true}"));
            this.mvc.perform(get(ADMIN)).andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.methods[0].id").value("password"))
                    .andExpect(jsonPath("$.methods[0].available").value(true))
                    .andExpect(jsonPath("$.methods[0].createdAt").exists())
                    .andExpect(jsonPath("$.methods[1].enabled").value(true))
                    .andExpect(jsonPath("$.methods[1].supported").value(false))
                    .andExpect(jsonPath("$.methods[1].available").value(false));
            assertEquals(409, this.update("password", "{\"enabled\":false}"));
            assertEquals(204, this.update("retired", "{\"enabled\":false}"));
            assertEquals(409, this.update("retired", "{\"enabled\":true}"));
            return null;
        });
        assertTrue(this.access.isEnabled("password"));
        assertEquals(Set.of("password"), this.access.getAvailableMethods());
        this.mvc.perform(get(PUBLIC)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string("{\"methods\":[\"password\"]}"));
        assertEquals(1, output.getAll().lines().filter(line -> line.contains(CHANGE)).count());
    }

    @Test
    void rejectsInvalidRequestsWithoutCreatingRows() throws Exception {
        this.jdbc.update("DELETE FROM login_methods");
        assertFalse(this.access.isEnabled("password"));
        this.authorization.executeAsAuthenticated(Optional.of(this.admin), () -> {
            var status = this.access.getMethods().getFirst();
            assertTrue(status.supported());
            assertFalse(status.configured());
            assertFalse(status.available());
            for (var body : List.of("{}", "{\"enabled\":null}", "{\"enabled\":1}", "{\"enabled\":\"true\"}",
                    "{\"enabled\":true,\"role\":\"Super\"}", "[]", "invalid")) {
                assertEquals(400, this.update("password", body), body);
            }
            assertEquals(400, this.update("PASSWORD", "{\"enabled\":true}"));
            assertEquals(404, this.update("missing", "{\"enabled\":true}"));
            assertEquals(409, this.update("password", "{\"enabled\":true}"));
            return null;
        });
        assertEquals(0, this.jdbc.queryForObject("SELECT count(*) FROM login_methods", Integer.class));
    }

    @Test
    @CaptureServiceLogs
    void rollbackDoesNotPublishOrPersistTheChange(CapturedOutput output, @Autowired TransactionOperations transactions) {
        transactions.executeWithoutResult(status -> {
            this.authorization.executeAsAuthenticated(Optional.of(this.admin), () -> {
                this.access.setEnabled("password", true);
                return null;
            });
            assertTrue(this.access.isEnabled("password"));
            status.setRollbackOnly();
        });
        assertFalse(this.access.isEnabled("password"));
        assertFalse(output.getAll().contains(CHANGE));
    }

    @Test
    void unavailableStorageDoesNotExposeDatabaseDetails() throws Exception {
        this.jdbc.execute("ALTER TABLE login_methods RENAME TO unavailable");
        try {
            this.mvc.perform(get(PUBLIC)).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.detail").value("Login method settings are unavailable"));
            this.authorization.executeAsAuthenticated(Optional.of(this.admin), () -> {
                assertEquals(503, this.update("password", "{\"enabled\":true}"));
                return null;
            });
        } finally {
            this.jdbc.execute("ALTER TABLE unavailable RENAME TO login_methods");
        }
    }

    @Test
    void concurrentDisablesLeaveOneAvailableMethod(@Autowired JpaLoginMethodRepository repository) throws Exception {
        var registry = new LoginMethodRegistry(List.of(new PasswordProvider(), () -> "fixture"));
        var access = this.authorization.protect(LoginMethodAccess.class, new LoginMethodManager(registry, repository));
        this.jdbc.update("UPDATE login_methods SET enabled = true");
        this.insert("fixture", true);
        var barrier = new CyclicBarrier(2);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var attempts = registry.methods().stream().map(id -> workers.submit(() ->
                    this.authorization.executeAsAuthenticated(Optional.of(this.admin), () -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        try {
                            access.setEnabled(id, false);
                            return true;
                        } catch (LoginMethodException exception) {
                            assertEquals(LoginMethodException.Reason.LAST_AVAILABLE_METHOD, exception.reason());
                            return false;
                        }
                    }))).toList();
            assertNotEquals(attempts.getFirst().get(10, TimeUnit.SECONDS), attempts.getLast().get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, access.getAvailableMethods().size());
    }
}
