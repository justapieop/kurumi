package dev.justapie.kurumi.infrastructure.auth;

import lombok.Value;
import lombok.experimental.Accessors;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@Component
@Value
@Accessors(fluent = true)
public class LoginMethodRegistry {
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z][a-z0-9_-]{0,63}");

    Set<String> methods;

    public LoginMethodRegistry(List<LoginMethodProvider> providers) {
        var methods = new HashSet<String>();

        for (var provider : providers) {
            var id = provider.id();

            if (!isValid(id)) {
                throw new IllegalStateException("Invalid login method identifier");
            }

            if (!methods.add(id)) {
                throw new IllegalStateException("Duplicate login method identifier: " + id);
            }
        }

        this.methods = Set.copyOf(methods);
    }

    public static boolean isValid(String id) {
        return id != null && IDENTIFIER.matcher(id).matches();
    }

    public boolean supports(String id) {
        return id != null && this.methods.contains(id);
    }
}
