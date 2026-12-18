package dev.justapie.kurumi.infrastructure.auth;

import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public final class LoginMethodRegistry {
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z][a-z0-9_-]{0,63}");

    private final Map<String, LoginMethodProvider> byType;
    private final Set<String> fixedIds;

    public LoginMethodRegistry(List<LoginMethodProvider> providers) {
        var byType = new HashMap<String, LoginMethodProvider>();
        var fixedIds = new HashSet<String>();

        for (var provider : providers) {
            var type = provider.type();
            if (type == null || type.isBlank() || byType.putIfAbsent(type, provider) != null) {
                throw new IllegalStateException("Invalid or duplicate login method type: " + type);
            }
            provider.fixedId().ifPresent(id -> {
                if (!isValid(id) || !fixedIds.add(id)) {
                    throw new IllegalStateException("Invalid or duplicate login method identifier: " + id);
                }
            });
        }

        this.byType = Map.copyOf(byType);
        this.fixedIds = Set.copyOf(fixedIds);
    }

    public static boolean isValid(String id) {
        return id != null && IDENTIFIER.matcher(id).matches();
    }

    public Set<String> fixedIds() {
        return this.fixedIds;
    }

    public boolean supports(String id, String type) {
        return this.resolve(id, type).isPresent();
    }

    Optional<LoginMethodProvider> resolve(String id, String type) {
        if (!isValid(id) || type == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(this.byType.get(type))
                .filter(provider -> provider.fixedId().map(id::equals).orElseGet(() -> !this.fixedIds.contains(id)));
    }
}
