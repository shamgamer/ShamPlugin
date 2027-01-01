package dev.shoam;

import me.clip.placeholderapi.PlaceholderAPI;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import dev.shoam.streaks.LoginStreakManager;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;

final class LoginRewardReminder implements Listener {

    private static final String NOTIFY_PERMISSION = "shamplugin.streaks.notify";
    private static final String NOTIFY_PERMISSION_PREFIX = "shamplugin.streaks.notify.";

    private final JavaPlugin plugin;
    private final LoginStreakManager streakManager;
    private final NamespacedKey soundKey;
    private final MiniMessage mini = MiniMessage.miniMessage();

    LoginRewardReminder(JavaPlugin plugin, LoginStreakManager manager) {
        this.plugin = plugin;
        this.streakManager = manager;
        String path = "axrewards.login-reminder.sound.";
        boolean enabled = plugin.getConfig().getBoolean(path + "enabled", false);
        String name = plugin.getConfig().getString(path + "name", "entity.experience_orb.pickup");
        soundKey = enabled ? NamespacedKey.fromString(name.trim().toLowerCase(Locale.ROOT)) : null;
        if (enabled && soundKey == null) plugin.getLogger().warning("Invalid reminder sound key: " + name);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        if (!plugin.getConfig().getBoolean("axrewards.login-reminder.enabled", true)) return;

        Player player = event.getPlayer();
        if (!player.hasPermission(NOTIFY_PERMISSION)) return;

        if (!Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")
                || !Bukkit.getPluginManager().isPluginEnabled("AxRewards")) {
            return;
        }

        long delay = plugin.getConfig().getLong("axrewards.login-reminder.delay-ticks", 2L);
        String placeholder = plugin.getConfig().getString(
                "axrewards.login-reminder.placeholder",
                "%axrewards_collectable%"
        );
        String command = plugin.getConfig().getString(
                "axrewards.login-reminder.command",
                "/daily"
        );

        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!plugin.isEnabled() || !player.isOnline()) return;
            String raw = PlaceholderAPI.setPlaceholders(player, placeholder).trim();
            if (raw.isEmpty()) return;

            int count;
            try {
                count = Integer.parseInt(raw);
            } catch (NumberFormatException ignored) {
                return;
            }

            int unavailableRewards = NumericPermission.highest(player, NOTIFY_PERMISSION_PREFIX, 0);
            int availableCount = Math.max(0, count - unavailableRewards);
            if (availableCount == 0) return;

            String template = availableCount == 1
                    ? plugin.getConfig().getString("axrewards.login-reminder.message-single")
                    : plugin.getConfig().getString("axrewards.login-reminder.message-multiple");

            if (template == null || template.isEmpty()) return;

            var streakFuture = streakManager != null && template.contains("<stk>")
                    ? streakManager.getCurrentStreakAsync(player.getUniqueId(), player.getName(), player)
                    : CompletableFuture.completedFuture(0);
            streakFuture.whenComplete((streak, throwable) -> {
                if (!plugin.isEnabled()) return;
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!plugin.isEnabled() || !player.isOnline() || !player.hasPermission(NOTIFY_PERMISSION)) {
                        return;
                    }

                    int currentStreak = throwable == null ? streak : 0;
                    if (throwable != null) {
                        plugin.getLogger().warning("Failed to load login streak for " + player.getName() + ": " + throwable.getMessage());
                    }

                    String rendered = template
                            .replace("<count>", String.valueOf(availableCount))
                            .replace("<cmd>", command)
                            .replace("<stk>", String.valueOf(currentStreak));

                    Component message = mini.deserialize(rendered)
                            .replaceText(builder ->
                                    builder.matchLiteral(command)
                                            .replacement(
                                                    Component.text(command)
                                                            .clickEvent(ClickEvent.runCommand(command))
                                            )
                            );

                    player.sendMessage(message);
                    playSound(player);
                });
            });

        }, delay);
    }

    private void playSound(Player player) {
        if (soundKey == null) return;
        Sound sound = Registry.SOUNDS.get(soundKey);
        if (sound == null) return;

        float volume = (float) plugin.getConfig().getDouble("axrewards.login-reminder.sound.volume", 1.0);
        float pitch = (float) plugin.getConfig().getDouble("axrewards.login-reminder.sound.pitch", 1.0);

        player.playSound(player.getLocation(), sound, volume, pitch);
    }

}