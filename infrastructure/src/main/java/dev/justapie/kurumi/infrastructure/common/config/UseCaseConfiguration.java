package dev.justapie.kurumi.infrastructure.common.config;

import dev.justapie.kurumi.application.role.ports.out.RoleIdGenerator;
import dev.justapie.kurumi.application.role.ports.out.RoleRepository;
import dev.justapie.kurumi.application.role.ports.in.CreateRoleUseCase;
import dev.justapie.kurumi.application.role.services.CreateRoleService;
import dev.justapie.kurumi.application.token.ports.out.TokenSigner;
import dev.justapie.kurumi.application.token.ports.in.SignTokenUseCase;
import dev.justapie.kurumi.application.token.services.SignTokenService;
import dev.justapie.kurumi.application.user.ports.out.UserIdGenerator;
import dev.justapie.kurumi.application.user.ports.out.UserRepository;
import dev.justapie.kurumi.application.user.ports.in.CreateUserUseCase;
import dev.justapie.kurumi.application.user.services.CreateUserService;
import dev.justapie.kurumi.infrastructure.security.UseCaseAuthorization;
import org.springframework.aop.Advisor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.transaction.config.TransactionManagementConfigUtils;

@Configuration(proxyBeanMethods = false)
public class UseCaseConfiguration {
    @Bean
    public UseCaseAuthorization useCaseAuthorization(
            @Qualifier(TransactionManagementConfigUtils.TRANSACTION_ADVISOR_BEAN_NAME) Advisor transactionAdvisor) {
        return new UseCaseAuthorization(transactionAdvisor);
    }

    @Bean
    @Lazy(false)
    public SignTokenUseCase signTokenUseCase(UseCaseAuthorization authorization, TokenSigner signer) {
        return authorization.protect(SignTokenUseCase.class, new SignTokenService(signer));
    }

    @Bean
    @Lazy(false)
    public CreateRoleUseCase createRoleUseCase(UseCaseAuthorization authorization,
                                        RoleIdGenerator ids, RoleRepository roles) {
        return authorization.protect(CreateRoleUseCase.class, new CreateRoleService(ids, roles));
    }

    @Bean
    @Lazy(false)
    public CreateUserUseCase createUserUseCase(UseCaseAuthorization authorization,
                                        UserIdGenerator ids, UserRepository users) {
        return authorization.protect(CreateUserUseCase.class, new CreateUserService(users, ids));
    }
}
