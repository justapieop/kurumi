package dev.justapie.kurumi.infrastructure.auth;

import dev.justapie.kurumi.infrastructure.auth.persistence.JpaLoginMethodRepository;
import dev.justapie.kurumi.infrastructure.auth.persistence.LoginMethodEntity;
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
        var available = new TreeSet<String>();
        for (var method : this.repository.findByEnabledTrue()) {
            if (this.supports(method)) {
                available.add(method.getId());
            }
        }
        return Collections.unmodifiableSet(available);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isEnabled(String id) {
        return LoginMethodRegistry.isValid(id)
                && this.repository.findByIdAndEnabledTrue(id).filter(this::supports).isPresent();
    }

    @Override
    @Transactional(readOnly = true)
    public List<LoginMethodStatus> getMethods() {
        var methods = new TreeMap<String, LoginMethodStatus>();
        for (var id : this.registry.fixedIds()) {
            methods.put(id, new LoginMethodStatus(id, true, false, false, null, null));
        }
        for (var method : this.repository.findAllMethods()) {
            var id = method.getId();
            var provider = this.registry.resolve(id, method.getType());
            methods.put(id, new LoginMethodStatus(id, provider.isPresent(), true,
                    method.isEnabled(), method.getCreatedAt(), provider.flatMap(p -> p.callbackUrl(id)).orElse(null)));
        }
        return List.copyOf(methods.values());
    }

    @Override
    @Transactional
    public void setEnabled(String id, boolean enabled) {
        if (!LoginMethodRegistry.isValid(id)) {
            throw new LoginMethodException(INVALID_IDENTIFIER);
        }

        var methods = this.repository.findAllForUpdate();
        var target = methods.stream().filter(method -> id.equals(method.getId())).findFirst()
                .orElseThrow(() -> new LoginMethodException(this.registry.fixedIds().contains(id)
                        ? UNCONFIGURED_METHOD : UNKNOWN_METHOD));

        var supported = this.supports(target);
        if (enabled && !supported) {
            throw new LoginMethodException(UNSUPPORTED_METHOD);
        }
        if (target.isEnabled() == enabled) {
            return;
        }
        if (!enabled && supported && methods.stream().noneMatch(method -> !id.equals(method.getId())
                && method.isEnabled() && this.supports(method))) {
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

    private boolean supports(LoginMethodEntity method) {
        return this.registry.supports(method.getId(), method.getType());
    }
}
