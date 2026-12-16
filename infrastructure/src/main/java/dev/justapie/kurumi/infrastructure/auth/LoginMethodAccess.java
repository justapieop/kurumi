package dev.justapie.kurumi.infrastructure.auth;

import dev.justapie.kurumi.application.annotations.AllowAnonymous;
import dev.justapie.kurumi.application.annotations.RequirePermission;
import dev.justapie.kurumi.domain.role.Permission;

import java.util.List;
import java.util.Set;

public interface LoginMethodAccess {
    @AllowAnonymous
    Set<String> getAvailableMethods();

    @AllowAnonymous
    boolean isEnabled(String id);

    @RequirePermission(Permission.Super)
    List<LoginMethodStatus> getMethods();

    @RequirePermission(Permission.Super)
    void setEnabled(String id, boolean enabled);
}
