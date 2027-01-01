package dev.shoam;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

public final class UpdateLoginNotifier implements Listener {
    private final Manager plugin;

    private final Set<UUID> notifiedThisVersion = new HashSet<>();
    private String lastVersion;

    public UpdateLoginNotifier(Manager plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        if (!plugin.getConfig().getBoolean("update-checker.notify-ops-on-login", true)) return;

        var player = event.getPlayer();
        if (!player.isOp()) return;

        var update = plugin.availableUpdate();
        if (update == null || update.version() == null || update.message() == null || update.message().isBlank()) return;
        if (update.version().equals(lastVersion) && notifiedThisVersion.contains(player.getUniqueId())) return;

        long delayTicks = plugin.getConfig().getLong(
                "update-checker.notify-ops-on-login-delay-ticks", 30L
        );

        Bukkit.getScheduler().runTaskLater(plugin, () -> sendOnce(player, update), delayTicks);
    }

    // Both paths run on the server thread. A delayed login may race the periodic check.
    void sendOnce(Player player, Manager.Update update) {
        if (!update.equals(plugin.availableUpdate()) || !player.isOnline() || !player.isOp()) return;
        if (!update.version().equals(lastVersion)) {
            lastVersion = update.version();
            notifiedThisVersion.clear();
        }
        if (notifiedThisVersion.contains(player.getUniqueId())) return;
        player.sendMessage("§e" + update.message());
        notifiedThisVersion.add(player.getUniqueId());
    }
}