package dev.justapie.kurumi.infrastructure.auth.providers;

import dev.justapie.kurumi.infrastructure.auth.LoginMethodProvider;
import org.springframework.stereotype.Component;

@Component
public class PasswordProvider implements LoginMethodProvider {
    @Override
    public String id() {
        return "password";
    }
}
