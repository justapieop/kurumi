package dev.justapie.kurumi.infrastructure.security;

import dev.justapie.kurumi.application.annotations.AllowAnonymous;
import dev.justapie.kurumi.application.annotations.RequireAuthentication;
import dev.justapie.kurumi.application.role.ports.out.RoleIdGenerator;
import dev.justapie.kurumi.application.role.ports.out.RoleRepository;
import dev.justapie.kurumi.application.token.ports.out.TokenSigner;
import dev.justapie.kurumi.application.user.ports.out.UserIdGenerator;
import dev.justapie.kurumi.application.user.ports.out.UserRepository;
import dev.justapie.kurumi.infrastructure.common.config.UseCaseConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringJUnitConfig
@MockitoBean(types = {RoleIdGenerator.class, RoleRepository.class, UserIdGenerator.class, UserRepository.class, TokenSigner.class})
class UseCaseTransactionTest {
    public interface Operations {
        @RequireAuthentication
        void insert(int id);

        @AllowAnonymous
        boolean readOnly();

        @AllowAnonymous
        boolean active();
    }

    private record Delegate(JdbcTemplate jdbc) implements Operations {
        @Override
        @Transactional
        public void insert(int id) {
            this.jdbc.update("insert into events (id) values (?)", id);
            if (id < 0) throw new IllegalArgumentException();
        }

        @Override
        @Transactional(readOnly = true)
        public boolean readOnly() {
            return TransactionSynchronizationManager.isCurrentTransactionReadOnly();
        }

        @Override
        public boolean active() {
            return TransactionSynchronizationManager.isActualTransactionActive();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @Import(UseCaseConfiguration.class)
    static class Fixture {
        @Bean
        EmbeddedDatabase database() {
            return new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true).build();
        }

        @Bean
        JdbcTransactionManager transactionManager(EmbeddedDatabase database) {
            return new JdbcTransactionManager(database);
        }

        @Bean
        Operations operations(UseCaseAuthorization authorization, EmbeddedDatabase database) {
            return authorization.protect(Operations.class, new Delegate(new JdbcTemplate(database)));
        }
    }

    @Autowired private Operations operations;
    @MockitoSpyBean private JdbcTransactionManager transactions;

    @Test
    void deniesBeforeStartingATransaction() {
        assertThrows(UseCaseAccessDeniedException.class, () -> this.operations.insert(1));
        verify(this.transactions, never()).getTransaction(any());
    }

    @Test
    void onlyInterceptsTransactionalMethods() {
        assertFalse(this.operations.active());
        assertTrue(this.operations.readOnly());
        verify(this.transactions).getTransaction(any());
    }

    @Test
    void commitsSuccessfulCallsAndRollsBackFailures(@Autowired UseCaseAuthorization authorization,
                                                    @Autowired EmbeddedDatabase database) {
        var jdbc = new JdbcTemplate(database);
        jdbc.execute("create table events (id int primary key)");
        authorization.executeAsAuthenticated(Optional.empty(), () -> {
            this.operations.insert(1);
            assertThrows(IllegalArgumentException.class, () -> this.operations.insert(-1));
            return null;
        });
        assertEquals(1, jdbc.queryForObject("select id from events", Integer.class));
        verify(this.transactions, times(2)).getTransaction(any());
    }
}
