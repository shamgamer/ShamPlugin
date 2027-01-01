package dev.shoam.streaks;

import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.StringUtil;
import org.jspecify.annotations.NonNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static dev.shoam.streaks.LoginStreakManager.RewardDispatch.recipientMismatch;

public class RewardCommand {

    private static final String[] REWARD_BASES = {
            "axrewards.login-streaks.rewards",
            "login_streaks.rewards"
    };

    private final JavaPlugin plugin;
    private final LoginStreakManager manager;
    private final Executor main;

    public RewardCommand(JavaPlugin plugin, LoginStreakManager manager) {
        this.plugin = plugin;
        this.manager = manager;
        this.main = task -> plugin.getServer().getScheduler().runTask(plugin, task);
    }

    int pendingPage(String... args) {
        if (args.length == 0 || !args[0].equalsIgnoreCase("pending")) return 0;
        if (args.length == 1) return 1;
        if (args.length != 2) return 0;
        boolean explicit = args[1].startsWith("--page=");
        String page = explicit ? args[1].substring(7) : args[1];
        if (!page.matches("[1-9]\\d{0,8}") || (!explicit && resolveType(page) != null)) return 0;
        return Integer.parseInt(page);
    }

    public boolean handleReward(@NonNull CommandSender sender, String @NonNull [] args) {
        if (sender instanceof Player player) {
            if (!player.isOp() && !player.hasPermission("shamplugin.admin")) {
                sender.sendMessage("§cYou do not have permission.");
                return true;
            }
        }

        int page = pendingPage(args);
        if (page > 0) {
            manager.pendingRewardsAsync(page).whenCompleteAsync((lines, error) -> {
                if (error != null) sender.sendMessage("§cCould not read pending rewards.");
                else if (lines.isEmpty()) sender.sendMessage("No pending rewards on page " + page + ".");
                else lines.forEach(sender::sendMessage);
            }, main);
            return true;
        }
        int last = args.length - 1;
        String resume = last >= 0 && args[last].startsWith("--resume=") ? args[last--].substring(9) : null;
        if (last < 1 || (resume != null && !resume.matches("-?\\d{1,10}/[1-9]\\d{0,8}(?:@[a-z0-9-]+)?"))) {
            sender.sendMessage("§cUsage: /sham streak reward <player> <type> [--resume=<tier>/<command-number>]");
            return true;
        }

        String targetName = String.join(" ", Arrays.copyOf(args, last));
        String typeInput = args[last].trim();

        ConfigurationSection type = resolveType(typeInput);
        ConfigurationSection bonusesSection = type != null
                && type.get("bonuses", null) instanceof ConfigurationSection bonuses ? bonuses : null;
        if (bonusesSection == null && resume == null) {
            sender.sendMessage("§7No rewards configured for type: " + typeInput);
            return true;
        }

        boolean shouldIncrement = type != null && type.getBoolean("streak", false);

        manager.inWriteOrder(targetName, () -> resolveRewardTarget(targetName, typeInput, resume)
                .thenComposeAsync(target -> {
                    if (!target.found()) {
                        return CompletableFuture.completedFuture(new RewardResult(target, null));
                    }
                    return claimReward(target, typeInput, bonusesSection, shouldIncrement, resume)
                            .thenApply(claimResult -> new RewardResult(target, claimResult));
                }, main))
                .whenCompleteAsync((result, throwable) -> {
                    if (throwable != null) {
                        Throwable cause = throwable instanceof java.util.concurrent.CompletionException
                                && throwable.getCause() != null ? throwable.getCause() : throwable;
                        String reason = cause instanceof java.util.concurrent.TimeoutException
                                ? "Player lookup timed out. Try again." : cause.getMessage();
                        String failure = "Failed to process " + typeInput + " for " + targetName + ": " + reason;
                        plugin.getLogger().warning(failure);
                        if (!(sender instanceof org.bukkit.command.ConsoleCommandSender)) sender.sendMessage("§c" + failure);
                        return;
                    }

                    if (!result.target().found()) {
                        sender.sendMessage(StreakTargetResolver.failureMessage(result.target()));
                        return;
                    }

                    LoginStreakManager.ClaimResult claimResult = result.claimResult();
                    if (claimResult == null) {
                        sender.sendMessage("§cThis reward uses %player% in its commands and the resolved name contains spaces. "
                                + "Enable Floodgate's replace-spaces option before claiming this reward.");
                        return;
                    }
                    if (claimResult.transferCooldown()) {
                        sender.sendMessage("§eStreak reward skipped: the transferred streak already has a claim in this window.");
                        return;
                    }
                    String resolvedName = result.target().name();
                    Integer selectedThreshold = selectThreshold(bonusesSection, claimResult.rewardStreak());

                    if (resume != null) {
                        sender.sendMessage("§aResumed reward " + typeInput + " for " + resolvedName + ".");
                        return;
                    } else if (selectedThreshold == null) {
                        sender.sendMessage("§7No reward configured for streak " + claimResult.rewardStreak() + " (" + typeInput + ").");
                    } else if (getConfiguredCommands(bonusesSection, selectedThreshold).isEmpty()) {
                        sender.sendMessage("§7No commands configured for threshold " + selectedThreshold + " (" + typeInput + ").");
                    } else {
                        sender.sendMessage("§aProcessed reward for " + resolvedName + " (threshold " + selectedThreshold + ", " + typeInput + ").");
                    }
                    sendStreakUpdateMessage(sender, resolvedName, shouldIncrement || claimResult.streakIncremented(), claimResult);
                }, main);

        return true;
    }

    CompletableFuture<StreakTargetResolver.Target> resolveRewardTarget(String name, String type, String resume) {
        var uuid = resume == null ? null : StreakTargetResolver.parseUuid(name);
        if (uuid == null) return StreakTargetResolver.resolve(plugin, manager, name, false);

        // A profile can link or unlink after dispatch. An explicit UUID can recover the original claim.
        return manager.findPendingRewardNameAsync(uuid, type, resume).thenApplyAsync(savedName -> {
            if (savedName == null) throw new IllegalArgumentException("Cannot resume. No pending reward for " + uuid + ".");
            Player online = plugin.getServer().getPlayer(uuid);
            return new StreakTargetResolver.Target(
                    uuid, online == null ? savedName : online.getName(), online, null, null, null, null, name);
        }, main);
    }

    CompletableFuture<LoginStreakManager.ClaimResult> claimReward(
            StreakTargetResolver.Target target, String type, ConfigurationSection bonuses,
            boolean shouldIncrement, String resume) {
        var tiers = new TreeMap<Integer, List<String>>();
        rewardThresholds(bonuses).forEach(key -> tiers.put(key, getConfiguredCommands(bonuses, key)));
        var request = new LoginStreakManager.RewardRequest(type, resume, streak -> {
            var tier = tiers.floorEntry(streak);
            return tier == null || tier.getValue().isEmpty() ? null
                    : new LoginStreakManager.RewardDelivery(tier.getKey(), tier.getValue());
        }, (delivery, start, journal) -> dispatchReward(target, delivery, start, journal));
        return manager.processRewardAsync(target, shouldIncrement, request);
    }

    private CompletableFuture<Boolean> dispatchReward(StreakTargetResolver.Target target,
            LoginStreakManager.RewardDelivery delivery, int start,
            Supplier<CompletableFuture<Void>> journal) {
        var commands = delivery.commands();
        boolean verify = commands.subList(start, commands.size()).stream().anyMatch(c -> c.contains("%player%"));
        var check = verify ? verifyRecipient(target) : CompletableFuture.completedFuture(true);
        // A rejected name must not leave a pending claim. Recheck after the journal write.
        return check.thenCompose(offlineVerified -> journal.get().thenApply(ignored -> offlineVerified))
                .thenApplyAsync(offlineVerified -> {
            var server = plugin.getServer();
            if (verify) {
                var owner = server.getPlayerExact(target.name());
                var known = owner != null ? owner : server.getOfflinePlayerIfCached(target.name());
                if ((owner == null && !offlineVerified) || (known != null && !target.uuid().equals(known.getUniqueId()))) {
                    return false; // No dispatch attempted. A fresh journal can safely be discarded.
                }
            }
            for (int i = start; i < commands.size(); i++) {
                String command = commands.get(i).replace("%player%", target.name());
                try {
                    if (server.dispatchCommand(server.getConsoleSender(), command)) continue;
                } catch (RuntimeException ex) {
                    throw dispatchFailure(i, delivery, ex);
                }
                throw dispatchFailure(i, delivery, null);
            }
            return true;
        }, main);
    }

    private CompletableFuture<Boolean> verifyRecipient(StreakTargetResolver.Target target) {
        return CompletableFuture.supplyAsync(() -> {
            var server = plugin.getServer();
            // An online name is checked again at dispatch. A saved name alone cannot verify an offline owner.
            var owner = server.getPlayerExact(target.name());
            if (owner != null) {
                if (!target.uuid().equals(owner.getUniqueId())) throw recipientMismatch();
                return CompletableFuture.completedFuture(false);
            }
            return StreakTargetResolver.offlineProfile(server, target.name()).thenApply(profile -> {
                if (profile == null || !target.uuid().equals(profile.uuid())) throw recipientMismatch();
                return true;
            });
        }, main).thenCompose(result -> result);
    }

    private static IllegalStateException dispatchFailure(int sent, LoginStreakManager.RewardDelivery delivery, RuntimeException cause) {
        return new IllegalStateException("Tier " + delivery.tier() + ": " + sent + "/" + delivery.commands().size()
                + " commands accepted. Check command "
                + (sent + 1) + ". Streak unchanged. After verifying delivery, retry with --resume="
                + delivery.resumeAt(sent) + " to skip earlier commands.", cause);
    }

    public List<String> completeRewardTypes(String input) {
        return StringUtil.copyPartialMatches(input, getRewardTypes(), new ArrayList<>());
    }

    String getPlaceholderValue(String type, int streak) {
        return getPlaceholderValue(type, streak, false);
    }

    String getPlaceholderValue(String type, int streak, boolean transferCooldown) {
        ConfigurationSection reward = resolveType(type);
        if (reward == null) return null;
        if (transferCooldown && reward.getBoolean("streak", false)) return "0";
        String fallback = reward.getString("placeholder-value", "0");
        Integer threshold = reward.get("bonuses", null) instanceof ConfigurationSection bonuses
                ? selectThreshold(bonuses, streak) : null;
        return threshold == null ? fallback
                : reward.getString("bonuses." + threshold + ".placeholder-value", fallback);
    }

    private static Integer selectThreshold(ConfigurationSection bonuses, int streak) {
        return rewardThresholds(bonuses).filter(key -> key <= streak).max(Integer::compareTo).orElse(null);
    }

    private static Stream<Integer> rewardThresholds(ConfigurationSection bonuses) {
        if (bonuses == null) return Stream.empty();
        return bonuses.getKeys(false).stream().map(key -> {
            try {
                return Integer.parseInt(key);
            } catch (NumberFormatException ex) {
                return null;
            }
        }).filter(Objects::nonNull);
    }

    private ConfigurationSection resolveType(String typeInput) {
        if (typeInput == null || typeInput.isBlank()) return null;

        for (String base : REWARD_BASES) {
            if (!(plugin.getConfig().get(base, null) instanceof ConfigurationSection rewards)) continue;
            for (String key : rewards.getKeys(false)) {
                if (key.equalsIgnoreCase(typeInput) && rewards.get(key, null) instanceof ConfigurationSection type) {
                    return type;
                }
            }
        }
        return null;
    }

    private List<String> getRewardTypes() {
        Set<String> types = new LinkedHashSet<>();
        for (String base : REWARD_BASES) {
            if (plugin.getConfig().get(base, null) instanceof ConfigurationSection rewards) {
                types.addAll(rewards.getKeys(false));
            }
        }
        return new ArrayList<>(types);
    }

    static List<String> getConfiguredCommands(ConfigurationSection bonuses, int selectedThreshold) {
        Object tier = bonuses.get(Integer.toString(selectedThreshold), null);
        if (tier instanceof ConfigurationSection section) tier = section.get("commands", null);
        if (tier instanceof String command) return command.isBlank() ? List.of() : List.of(command);
        return tier instanceof List<?> commands ? commands.stream().filter(String.class::isInstance)
                .map(String.class::cast).filter(command -> !command.isBlank()).toList() : List.of();
    }

    private void sendStreakUpdateMessage(CommandSender sender, String resolvedName, boolean shouldIncrement, LoginStreakManager.ClaimResult claimResult) {
        if (!shouldIncrement) {
            return;
        }

        if (claimResult.streakIncremented()) {
            sender.sendMessage("§aIncremented streak for " + resolvedName + " to " + claimResult.currentStreak());
            return;
        }

        sender.sendMessage("§eStreak for " + resolvedName + " remains " + claimResult.currentStreak() + ".");
    }

    private record RewardResult(StreakTargetResolver.Target target, LoginStreakManager.ClaimResult claimResult) {
    }
}
