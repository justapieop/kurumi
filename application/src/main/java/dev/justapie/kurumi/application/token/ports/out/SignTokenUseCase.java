package dev.justapie.kurumi.application.token.ports.out;

import dev.justapie.kurumi.application.annotations.RequirePermission;
import dev.justapie.kurumi.domain.role.Permission;

public interface SignTokenUseCase {
    @RequirePermission(Permission.Super)
    String signToken(String data);
}
