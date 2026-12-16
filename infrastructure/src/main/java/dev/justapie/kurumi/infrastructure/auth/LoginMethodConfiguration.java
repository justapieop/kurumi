package dev.justapie.kurumi.infrastructure.auth;

import dev.justapie.kurumi.infrastructure.auth.persistence.JpaLoginMethodRepository;
import dev.justapie.kurumi.infrastructure.security.UseCaseAuthorization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@Configuration(proxyBeanMethods = false)
public class LoginMethodConfiguration {
    @Bean
    @Lazy(false)
    public LoginMethodAccess loginMethodAccess(UseCaseAuthorization authorization, LoginMethodRegistry registry, JpaLoginMethodRepository repository) {
        return authorization.protect(LoginMethodAccess.class, new LoginMethodManager(registry, repository));
    }
}
