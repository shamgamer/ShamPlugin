package dev.shoam.streaks;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.StringUtil;
import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public class StreakCommands implements CommandExecutor {

    private final LoginStreakManager manager;
    private final JavaPlugin plugin;

    public StreakCommands(JavaPlugin plugin, LoginStreakManager manager) {
        this.plugin = plugin;
        this.manager = manager;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command cmd, @NotNull String label,
                             @NotNull String @NotNull [] args) {
        return handleSelfStatus(sender);
    }

    public boolean handleSelfStatus(@NotNull CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("§cOnly players can use /streak.");
            return true;
        }
        String name = player.getName();
        var id = player.getUniqueId();
        sendStatus(sender, name, player, manager.inCommandOrder(id.toString(), () -> manager.getStatusAsync(id, name, player)));
        return true;
    }

    public boolean handleLeaderboard(@NotNull CommandSender sender, boolean highest) {
        int limit = plugin.getConfig().getInt("axrewards.login-streaks.leaderboard_display_length", 10);
        if (highest) {
            sendLeaderboard(sender, manager.getTopHighestAsync(limit), "Highest Streaks", "No streak history yet.", false);
        } else {
            sendLeaderboard(sender, manager.getTopCurrentAsync(limit), "Top Login Streaks", "No active streaks yet.", true);
        }
        return true;
    }

    private void sendLeaderboard(@NotNull CommandSender sender,
                                 @NotNull CompletableFuture<List<PlayerStreak>> future,
                                 @NotNull String title,
                                 @NotNull String emptyMessage,
                                 boolean current) {
        future.whenComplete((list, throwable) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (sender instanceof Player player && !player.isOnline()) {
                return;
            }
            if (throwable != null) {
                plugin.getLogger().warning("Failed to load streak leaderboard: " + throwable.getMessage());
                sender.sendMessage("§cCould not load the streak leaderboard right now.");
                return;
            }

            sender.sendMessage("§6" + title);
            if (list.isEmpty()) {
                sender.sendMessage("§7" + emptyMessage);
                return;
            }

            int index = 1;
            for (PlayerStreak streak : list) {
                sender.sendMessage("§e" + index + ". §f" + streak.username + " §7- §a" + (current ? streak.current : streak.highest));
                index++;
            }
        }));
    }

    public boolean handleGetStatus(@NotNull CommandSender sender, @NotNull String targetName) {
        manager.inCommandOrder(targetName, () -> StreakTargetResolver.resolve(plugin, manager, targetName, true))
                .whenComplete((target, throwable) -> Bukkit.getScheduler().runTask(plugin, () -> {
                    if (throwable != null) {
                        plugin.getLogger().warning("Failed to resolve streak target " + targetName + ": " + throwable.getMessage());
                        sender.sendMessage("§cCould not look up " + targetName + " right now.");
                        return;
                    }

                    if (!target.found()) {
                        sender.sendMessage(StreakTargetResolver.failureMessage(target));
                        return;
                    }

                    sendStatus(sender, target.name(), null,
                            manager.getExistingStatusAsync(target.streak(), target.player()));
                }));
        return true;
    }

    public boolean handleSet(@NotNull CommandSender sender, @NotNull String @NotNull [] args) {
        int valueIndex = args.length - 1;
        boolean modifyLastClaim = true;
        if (valueIndex > 0 && (args[valueIndex].equalsIgnoreCase("true") || args[valueIndex].equalsIgnoreCase("false"))) {
            modifyLastClaim = Boolean.parseBoolean(args[valueIndex--]);
        }
        if (valueIndex < 1) {
            sender.sendMessage("§cUsage: /sham streak set <player> <value> [modify-last-claim]");
            return true;
        }
        String targetName = String.join(" ", Arrays.copyOf(args, valueIndex));
        int value;
        try {
            value = Integer.parseInt(args[valueIndex]);
        } catch (NumberFormatException e) {
            sender.sendMessage("§cInvalid number.");
            return true;
        }

        if (value < 0) {
            sender.sendMessage("§cStreak value cannot be negative.");
            return true;
        }

        boolean updateLastClaim = modifyLastClaim;
        manager.inWriteOrder(targetName, () -> StreakTargetResolver.resolve(plugin, manager, targetName, false)
                .thenCompose(target -> {
                    if (!target.found()) {
                        return CompletableFuture.completedFuture(new SetResult(target, null));
                    }
                    return manager.setStreakAsync(target.uuid(), target.name(), value, updateLastClaim,
                                    target.bedrockUuid())
                            .thenApply(streak -> new SetResult(target, streak));
                }))
                .whenComplete((result, throwable) -> plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (throwable != null) {
                        if (throwable.getCause() instanceof IllegalArgumentException invalid) {
                            sender.sendMessage("§c" + invalid.getMessage());
                            return;
                        }
                        plugin.getLogger().warning("Failed to set streak for " + targetName + ": " + throwable.getMessage());
                        sender.sendMessage("§cCould not set the streak for " + targetName + ".");
                        return;
                    }

                    if (!result.target().found()) {
                        sender.sendMessage(StreakTargetResolver.failureMessage(result.target()));
                        return;
                    }

                    sender.sendMessage("§aSet " + result.target().name() + "'s streak to " + result.streak().current
                            + (updateLastClaim ? "" : " §7(last claim unchanged, expiry still applies)"));
                }));

        return true;
    }

    public List<String> completePlayerNames(@NotNull String input) {
        List<String> names = Bukkit.getOnlinePlayers().stream()
                .map(Player::getName)
                .toList();
        return StringUtil.copyPartialMatches(input, names, new ArrayList<>());
    }

    private void sendStatus(CommandSender sender, String name, Player self,
                            CompletableFuture<LoginStreakManager.StreakStatus> future) {
        future.whenComplete((status, throwable) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (self != null && !self.isOnline()) return;
            if (throwable != null) {
                plugin.getLogger().warning("Failed to load streak for " + name + ": " + throwable.getMessage());
                sender.sendMessage(self != null ? "§cCould not load your streak right now."
                        : "§cCould not load the streak for " + name + ".");
                return;
            }
            sendStatusMessage(sender, name, status, self != null);
        }));
    }

    private void sendStatusMessage(@NotNull CommandSender sender,
                                   @NotNull String resolvedName,
                                   LoginStreakManager.StreakStatus status,
                                   boolean self) {
        Duration graceReset = manager.getTimeUntilGraceReset();
        if (!self) {
            sender.sendMessage("§6Streak for " + resolvedName + ":");
        }
        sender.sendMessage("§aAvailable graces: §e" + status.availableGraces() + "/" + status.maxGraces() + " §7(" + formatDuration(status.timeUntilReset()) + ")");
        sender.sendMessage("§aGraces reset in: §e" + formatDuration(graceReset));
        sender.sendMessage("§aActive Streak: §e" + status.current() + " §7| §aHighest Streak: §e" + status.highest());
    }

    private String formatDuration(Duration duration) {
        if (duration == null) {
            return "N/A";
        }

        if (duration.isNegative()) duration = Duration.ZERO;
        long days = duration.toDays();
        int hours = duration.toHoursPart();
        int minutes = duration.toMinutesPart();
        int seconds = duration.toSecondsPart();

        StringBuilder out = new StringBuilder();

        if (days > 0) {
            out.append(days).append("d ");
        }
        if (hours > 0) {
            out.append(hours).append("h ");
        }
        if (minutes > 0) {
            out.append(minutes).append("m ");
        }
        if (seconds > 0 || out.isEmpty()) {
            out.append(seconds).append("s");
        }

        return out.toString().trim();
    }

    private record SetResult(StreakTargetResolver.Target target, PlayerStreak streak) {
    }
}
