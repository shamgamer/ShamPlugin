package dev.shoam.streaks;

import dev.shoam.streaks.LoginStreakManager.GraceOverrideResolver;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.model.user.User;
import net.luckperms.api.model.user.UserManager;
import org.bukkit.Server;

import dev.shoam.NumericPermission;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class LuckPermsGraceOverrideResolver implements GraceOverrideResolver {

    private static final String GRACE_PERMISSION_PREFIX = "shamplugin.graces.";

    private final UserManager userManager;

    private LuckPermsGraceOverrideResolver(UserManager userManager) {
        this.userManager = userManager;
    }

    static GraceOverrideResolver tryCreate(Server server) {
        LuckPerms luckPerms = server.getServicesManager().load(LuckPerms.class);
        if (luckPerms == null) {
            return null;
        }

        return new LuckPermsGraceOverrideResolver(luckPerms.getUserManager());
    }

    @Override
    public CompletableFuture<Integer> resolveGraceOverride(UUID uuid, String username) {
        User loadedUser = userManager.getUser(uuid);
        if (loadedUser != null) {
            return CompletableFuture.completedFuture(resolveGraceOverride(loadedUser));
        }

        return userManager.loadUser(uuid)
                .thenApply(user -> {
                    try {
                        return resolveGraceOverride(user);
                    } finally {
                        userManager.cleanupUser(user);
                    }
                });
    }

    private int resolveGraceOverride(User user) {
        return resolveGraceOverride(user.getCachedData().getPermissionData().getPermissionMap());
    }

    static int resolveGraceOverride(Map<String, Boolean> permissions) {
        int highest = -1;
        for (var entry : permissions.entrySet()) {
            if (Boolean.TRUE.equals(entry.getValue()))
                highest = Math.max(highest, NumericPermission.parse(entry.getKey(), GRACE_PERMISSION_PREFIX));
        }
        return highest;
    }
}
