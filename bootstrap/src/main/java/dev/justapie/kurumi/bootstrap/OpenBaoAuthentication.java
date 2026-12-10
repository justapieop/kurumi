package dev.justapie.kurumi.bootstrap;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.bootstrap.BootstrapRegistry;
import org.springframework.boot.bootstrap.BootstrapRegistryInitializer;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.vault.authentication.AppRoleAuthentication;
import org.springframework.vault.authentication.AppRoleAuthenticationOptions;
import org.springframework.vault.authentication.ClientAuthentication;
import org.springframework.vault.client.RestTemplateBuilder;
import org.springframework.vault.support.VaultToken;

public final class OpenBaoAuthentication implements BootstrapRegistryInitializer {
    @Override
    public void initialize(BootstrapRegistry registry) {
        registry.register(ClientAuthentication.class, context -> {
            var binder = context.get(Binder.class);
            var role = binder.bind("spring.cloud.vault.app-role.role-id", String.class).get();
            var tokenFile = binder.bind("kurumi.openbao.wrap-token-file", Path.class).get();
            var client = context.get(RestTemplateBuilder.class).build();
            return () -> {
                try {
                    var token = VaultToken.of(Files.readString(tokenFile).strip());
                    var options = AppRoleAuthenticationOptions.builder()
                            .roleId(AppRoleAuthenticationOptions.RoleId.provided(role))
                            .secretId(AppRoleAuthenticationOptions.SecretId.wrapped(token)).build();
                    return new AppRoleAuthentication(options, client).login();
                } catch (IOException e) {
                    throw new UncheckedIOException("Cannot read the OpenBao wrapping token file", e);
                }
            };
        });
    }
}
