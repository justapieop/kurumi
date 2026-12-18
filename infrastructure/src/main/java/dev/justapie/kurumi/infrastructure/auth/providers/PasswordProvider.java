package dev.justapie.kurumi.infrastructure.auth.providers;

import dev.justapie.kurumi.infrastructure.auth.LoginMethodProvider;
import org.springframework.stereotype.Component;

import java.util.Optional;

@Component
public class PasswordProvider implements LoginMethodProvider {
    @Override
    public String type() {
        return "PASSWORD";
    }

    @Override
    public Optional<String> fixedId() {
        return Optional.of("password");
    }
}
