package dev.justapie.kurumi.infrastructure.common.config;

import dev.justapie.kurumi.application.role.ports.in.RoleIdRepository;
import dev.justapie.kurumi.application.role.ports.in.RoleRepository;
import dev.justapie.kurumi.application.role.ports.out.CreateRoleUseCase;
import dev.justapie.kurumi.application.role.services.CreateRoleService;
import dev.justapie.kurumi.application.token.ports.in.TokenSigner;
import dev.justapie.kurumi.application.token.ports.out.SignTokenUseCase;
import dev.justapie.kurumi.application.token.services.SignTokenService;
import dev.justapie.kurumi.application.user.ports.in.UserIdRepository;
import dev.justapie.kurumi.application.user.ports.in.UserRepository;
import dev.justapie.kurumi.application.user.ports.out.CreateUserUseCase;
import dev.justapie.kurumi.application.user.services.CreateUserService;
import dev.justapie.kurumi.infrastructure.common.security.UseCaseAuthorization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@Configuration(proxyBeanMethods = false)
public class UseCaseConfiguration {
    @Bean
    public UseCaseAuthorization useCaseAuthorization() {
        return new UseCaseAuthorization();
    }

    @Bean
    @Lazy(false)
    public SignTokenUseCase signTokenUseCase(UseCaseAuthorization authorization, TokenSigner signer) {
        return authorization.protect(SignTokenUseCase.class, new SignTokenService(signer));
    }

    @Bean
    @Lazy(false)
    public CreateRoleUseCase createRoleUseCase(UseCaseAuthorization authorization,
                                        RoleIdRepository ids, RoleRepository roles) {
        return authorization.protect(CreateRoleUseCase.class, new CreateRoleService(ids, roles));
    }

    @Bean
    @Lazy(false)
    public CreateUserUseCase createUserUseCase(UseCaseAuthorization authorization,
                                        UserIdRepository ids, UserRepository users) {
        return authorization.protect(CreateUserUseCase.class, new CreateUserService(users, ids));
    }
}
