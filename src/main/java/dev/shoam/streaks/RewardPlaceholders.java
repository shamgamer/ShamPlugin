package dev.shoam.streaks;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;

public final class RewardPlaceholders extends PlaceholderExpansion implements Listener {
    private final Plugin plugin;
    private final LoginStreakManager manager;
    private final RewardCommand rewards;

    public RewardPlaceholders(Plugin plugin, LoginStreakManager manager, RewardCommand rewards) {
        this.plugin = plugin;
        this.manager = manager;
        this.rewards = rewards;
    }

    public static Runnable register(Plugin plugin, LoginStreakManager manager, RewardCommand rewards) {
        var expansion = new RewardPlaceholders(plugin, manager, rewards);
        if (!expansion.register()) return null;
        plugin.getServer().getPluginManager().registerEvents(expansion, plugin);
        plugin.getServer().getOnlinePlayers().forEach(manager::getRewardPreviewStreak);
        return expansion::unregister;
    }

    @Override public @NotNull String getIdentifier() { return "shamplugin"; }
    @Override public @NotNull String getAuthor() { return String.join(", ", plugin.getPluginMeta().getAuthors()); }
    @Override public @NotNull String getVersion() { return plugin.getPluginMeta().getVersion(); }
    @Override public boolean persist() { return true; }

    @Override
    public String onPlaceholderRequest(Player player, @NotNull String params) {
        if (!params.regionMatches(true, 0, "reward_", 0, 7)) return null;
        return rewards.getPlaceholderValue(params.substring(7),
                player == null ? 0 : manager.getRewardPreviewStreak(player),
                player != null && manager.hasRewardPreviewCooldown(player));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        manager.getRewardPreviewStreak(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        manager.forgetRewardPreview(event.getPlayer().getUniqueId());
    }
}