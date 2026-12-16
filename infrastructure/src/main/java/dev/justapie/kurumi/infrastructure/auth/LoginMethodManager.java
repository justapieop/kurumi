package dev.justapie.kurumi.infrastructure.auth;

import dev.justapie.kurumi.infrastructure.auth.persistence.JpaLoginMethodRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static dev.justapie.kurumi.infrastructure.auth.LoginMethodException.Reason.*;

@Slf4j(topic = "kurumi.audit.authentication")
@RequiredArgsConstructor
public class LoginMethodManager implements LoginMethodAccess {
    private final LoginMethodRegistry registry;
    private final JpaLoginMethodRepository repository;

    @Override
    @Transactional(readOnly = true)
    public Set<String> getAvailableMethods() {
        var available = new TreeSet<>(this.repository.findEnabledMethods());
        available.retainAll(this.registry.methods());
        return Collections.unmodifiableSet(available);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isEnabled(String id) {
        return this.registry.supports(id) && this.repository.existsByIdAndEnabledTrue(id);
    }

    @Override
    @Transactional(readOnly = true)
    public List<LoginMethodStatus> getMethods() {
        var methods = new TreeMap<String, LoginMethodStatus>();
        for (var id : this.registry.methods()) {
            methods.put(id, new LoginMethodStatus(id, true, false, false, null));
        }
        for (var method : this.repository.findAllMethods()) {
            var id = method.getId();
            methods.put(id, new LoginMethodStatus(id, this.registry.supports(id), true,
                    method.isEnabled(), method.getCreatedAt()));
        }
        return List.copyOf(methods.values());
    }

    @Override
    @Transactional
    public void setEnabled(String id, boolean enabled) {
        if (!LoginMethodRegistry.isValid(id)) {
            throw new LoginMethodException(INVALID_IDENTIFIER);
        }

        var supported = this.registry.supports(id);
        var methods = this.repository.findAllForUpdate();
        var target = methods.stream().filter(method -> id.equals(method.getId())).findFirst()
                .orElseThrow(() -> new LoginMethodException(supported ? UNCONFIGURED_METHOD : UNKNOWN_METHOD));

        if (enabled && !supported) {
            throw new LoginMethodException(UNSUPPORTED_METHOD);
        }
        if (target.isEnabled() == enabled) {
            return;
        }
        if (!enabled && supported && methods.stream().noneMatch(method -> !id.equals(method.getId())
                && method.isEnabled() && this.registry.supports(method.getId()))) {
            throw new LoginMethodException(LAST_AVAILABLE_METHOD);
        }

        target.setEnabled(enabled);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                log.info("Login method {} enabled={}", id, enabled);
            }
        });
    }
}
