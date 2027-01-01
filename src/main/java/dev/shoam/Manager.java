package dev.shoam;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import dev.shoam.streaks.LoginStreakManager;
import dev.shoam.streaks.RewardCommand;
import dev.shoam.streaks.RewardPlaceholders;
import dev.shoam.streaks.StreakCommands;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

public class Manager extends JavaPlugin {

    private static Manager instance;
    private volatile Alerts alertsHandler;
    private UptimeTracker tracker;
    private LoginStreakManager streakManager;
    private Runnable unregisterRewardPlaceholders;
    private record Registration(Command command, CommandMap map) {}
    private final Map<String, Registration> leaderboardCommands = new HashMap<>();

    record Update(String version, String message) {}
    private volatile Update update;

    Update availableUpdate() {
        return update;
    }

    public String getUpdateAvailableMessage() {
        Update current = update;
        return current == null ? null : current.message();
    }

    public String getUpdateAvailableVersion() {
        Update current = update;
        return current == null ? null : current.version();
    }

    public void setUpdateAvailable(String version, String message) {
        update = new Update(version, message);
    }

    public void clearUpdateAvailable() {
        update = null;
    }

    public boolean isDiscordAlertsEnabled() {
        return alertsHandler != null;
    }

    public Alerts getAlertsHandler() {
        return alertsHandler;
    }

    @Override
    public void onEnable() {
        instance = this;

        saveDefaultConfig();

        try {
            new VersionSupportChecker(this).logStartupReport(getConfig().getBoolean("debug", true));
        } catch (Throwable t) {
            warnOptionalFeatureLoadFailure("Version-Support-Checker", t);
        }

        if (getConfig().getBoolean("discord alerts.enabled", true)) {
            enableDiscordAlertsEarly();
        }

        if (getConfig().getBoolean("update-checker.enabled", true)) {
            try {
                long hours = Math.max(1, getConfig().getLong("update-checker.interval-hours", 12));
                long periodTicks = hours * 60L * 60L * 20L;
                var notifier = new UpdateLoginNotifier(this);
                Bukkit.getPluginManager().registerEvents(notifier, this);
                Bukkit.getScheduler().runTaskTimerAsynchronously(this, new UpdateChecker(this, notifier), 20L * 10L, periodTicks);
            } catch (Throwable t) {
                warnOptionalFeatureLoadFailure("Update-Checker", t);
            }
        }

        if (getConfig().getBoolean("uptime.enabled", true)) {
            try {
                tracker = new UptimeTracker(this);
                tracker.start();
                getLogger().info("✅ Uptime-Tracker enabled.");
            } catch (Throwable t) {
                warnOptionalFeatureLoadFailure("Uptime-Tracker", t);
                tracker = null;
            }
        }

        registerCommand("map", getConfig().getBoolean("map.enabled", true) ? new Commands() : null);
        registerCommand("help", getConfig().getBoolean("help.enabled", true) ? new Commands() : null);

        UptimeTracker.UptimeCommand uptimeCommand = null;
        if (tracker != null) {
            uptimeCommand = new UptimeTracker.UptimeCommand(tracker);
        }

        StreakCommands streakCommands = null;
        RewardCommand rewardCommand = null;

        if (getConfig().getBoolean("axrewards.login-streaks.enabled", true)) {
            try {
                streakManager = new LoginStreakManager(this);
                if (!streakManager.init()) {
                    getLogger().severe("❌ Login streaks disabled because the streak database failed to initialize.");
                    streakManager.shutdown();
                    streakManager = null;
                } else {
                    streakCommands = new StreakCommands(this, streakManager);
                    rewardCommand = new RewardCommand(this, streakManager);
                }
            } catch (Throwable t) {
                warnOptionalFeatureLoadFailure("Login-Streaks", t);
                if (streakManager != null) streakManager.shutdown();
                streakManager = null;
                streakCommands = null;
            }
        }
        registerCommand("streak", streakCommands);
        if (streakCommands != null) registerStreakLeaderboardCommands(streakCommands);

        try {
            Bukkit.getPluginManager().registerEvents(new LoginRewardReminder(this, streakManager), this);
        } catch (Throwable t) {
            warnOptionalFeatureLoadFailure("Reward-Reminders", t);
        }

        registerRewardPlaceholders(rewardCommand);

        ShamCommand shamCommand = new ShamCommand(uptimeCommand, streakCommands, rewardCommand);
        var command = Objects.requireNonNull(getCommand("sham"), "⚠️ Command 'sham' missing from plugin.yml");
        command.setExecutor(shamCommand);
        command.setTabCompleter(shamCommand);
    }

    private void registerRewardPlaceholders(RewardCommand rewards) {
        if (rewards == null || !getConfig().getBoolean("axrewards.login-streaks.reward-placeholders-enabled", false)
                || !getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) return;
        try {
            unregisterRewardPlaceholders = RewardPlaceholders.register(this, streakManager, rewards);
        } catch (Throwable t) {
            warnOptionalFeatureLoadFailure("Reward-Placeholders", t);
        }
    }

    private void enableDiscordAlertsEarly() {
        final var cfg = getConfig();

        String webhookUrl = trimToEmpty(cfg.getString("discord alerts.webhook-url", ""));
        String legacyToken = trimToEmpty(cfg.getString("discord alerts.token", ""));
        String legacyChannel = trimToEmpty(cfg.getString("discord alerts.channel", ""));
        String pingType = trimToEmpty(cfg.getString("discord alerts.ping", ""));

        Alerts.Severity alertLevel = parseAlertSeverity(
                cfg.getString("discord alerts.alert-level"),
                Alerts.Severity.WARN,
                "alert-level",
                false
        );
        Alerts.Severity pingLevel = parseAlertSeverity(
                cfg.getString("discord alerts.ping-level"),
                Alerts.Severity.ERROR,
                "ping-level",
                true
        );

        if (pingType.isEmpty()) {
            pingType = "@everyone";
        }

        List<String> ignore = new ArrayList<>(cfg.getStringList("discord alerts.ignore"));
        boolean includeStackTrace = cfg.getBoolean("discord alerts.stacktrace", false);

        if (!legacyToken.isBlank() || !legacyChannel.isBlank()) {
            getLogger().warning("⚠️ Legacy Discord bot settings detected under 'discord alerts.token/channel'. Switch to 'discord alerts.webhook-url' for alerts.");
        }

        if (webhookUrl.isBlank()) {
            getLogger().warning("⚠️ Discord alert webhook-url not set in config.yml.");
            return;
        }

        try {
            alertsHandler = new Alerts(webhookUrl, pingType, ignore, alertLevel, pingLevel, includeStackTrace,
                    cfg.getBoolean("discord alerts.per-event", false));

            alertsHandler.registerJulHandler(Logger.getLogger(""));

            getLogger().info("✅ Discord-Alerts enabled.");
        } catch (Throwable t) {
            warnOptionalFeatureLoadFailure("Discord-Alerts", t);
        }
    }

    private Alerts.Severity parseAlertSeverity(String raw, Alerts.Severity fallback, String keyName, boolean allowNone) {
        String value = trimToEmpty(raw);
        if (allowNone && value.equalsIgnoreCase("none")) {
            return null;
        }

        Alerts.Severity parsed = Alerts.Severity.fromConfig(value);
        if (parsed != null) {
            return parsed;
        }

        String accepted = allowNone ? "info, warn, error, none" : "info, warn, error";
        getLogger().warning("❌ Invalid discord alerts " + keyName + " value '" + value + "'. Using default '" +
                (fallback == null ? "none" : fallback.getConfigValue()) + "'. Accepted values: " + accepted + ".");
        return fallback;
    }

    private static String trimToEmpty(String s) {
        return (s == null) ? "" : s.trim();
    }

    @Override
    public void onDisable() {
        unregisterStreakLeaderboardCommands();
        if (unregisterRewardPlaceholders != null) {
            try {
                unregisterRewardPlaceholders.run();
            } catch (RuntimeException | LinkageError e) {
                getLogger().log(Level.WARNING, "Failed to unregister reward placeholders", e);
            }
            unregisterRewardPlaceholders = null;
        }

        if (tracker != null) {
            try {
                tracker.stop();
            } catch (Exception e) {
                getLogger().log(Level.WARNING, "❌ Failed to stop UptimeTracker cleanly: " + e.getMessage(), e);
            }
        }

        if (streakManager != null) {
            try {
                streakManager.shutdown();
            } catch (Exception e) {
                getLogger().log(Level.WARNING, "❌ Failed to stop LoginStreakManager cleanly: " + e.getMessage(), e);
            }
        }

        if (alertsHandler != null) {
            try {
                Logger rootLogger = Logger.getLogger("");
                rootLogger.removeHandler(alertsHandler);
                alertsHandler.close();
            } catch (Exception e) {
                getLogger().log(Level.WARNING, "❌ Failed to stop Discord-Alerts cleanly: " + e.getMessage(), e);
            }
            alertsHandler = null;
        }

        instance = null;
        getLogger().info("Sham Plugin disabled!");
    }

    private void registerCommand(String name, CommandExecutor executor) {

        var cmd = getCommand(name);

        if (cmd != null) {
            if (executor != null) {
                cmd.setExecutor(executor);
            } else {
                CommandMap commandMap = getServer().getCommandMap();
                removeCommandLabels(commandMap, cmd);
                cmd.unregister(commandMap);
            }
        } else {
            getLogger().warning("❌ Command '" + name + "' not found in plugin.yml");
        }
    }

    private void registerStreakLeaderboardCommands(StreakCommands streakCommands) {
        try {
            CommandMap commandMap = getServer().getCommandMap();
            String currentName = configuredLeaderboardName("streaktop", "streaktop");
            String highestName = configuredLeaderboardName("higheststreaktop", "higheststreaktop");
            List<String> names = List.of(currentName, highestName);
            registerLeaderboardCommand(commandMap, streakCommands, "streaktop", currentName, "st", false, names);
            registerLeaderboardCommand(commandMap, streakCommands, "higheststreaktop", highestName, "hst", true, names);
        } catch (RuntimeException e) {
            getLogger().log(Level.SEVERE, "Could not register configured streak leaderboard commands.", e);
        }
    }

    private void registerLeaderboardCommand(CommandMap commandMap, StreakCommands streakCommands,
                                            String key, String name, String defaultAlias, boolean highest,
                                            List<String> commandNames) {
        if (commandMap.getCommand(name) != null) {
            getLogger().warning("Streak leaderboard command '" + name + "' is already registered; skipping it.");
            return;
        }

        List<String> aliases = configuredLeaderboardAliases(getConfig(), key, defaultAlias, name,
                commandNames, alias -> commandMap.getCommand(alias) != null);

        Command command = createLeaderboardCommand(name, aliases, highest, streakCommands);
        // Track before registration so shutdown can also clean up a partial registration.
        leaderboardCommands.put(key, new Registration(command, commandMap));
        commandMap.register(getName().toLowerCase(Locale.ROOT), command);
        if (commandMap.getCommand(name) != command) {
            getLogger().warning("Could not register configured streak leaderboard command '" + name + "'.");
        }
    }

    String leaderboardHelp(String key) {
        Registration entry = leaderboardCommands.get(key);
        if (entry != null && entry.map().getCommand(entry.command().getName()) == entry.command())
            return "/" + entry.command().getName();
        return streakManager == null ? null : "/sham streak " + key;
    }

    private void unregisterStreakLeaderboardCommands() {
        for (var registration : leaderboardCommands.values()) {
            Command command = registration.command();
            CommandMap commandMap = registration.map();
            try {
                // Include aliases and namespaced entries, preserving labels replaced by other plugins.
                removeCommandLabels(commandMap, command);
                command.unregister(commandMap);
            } catch (RuntimeException e) {
                getLogger().log(Level.WARNING, "Could not unregister streak leaderboard command '"
                        + command.getName() + "'.", e);
            }
        }
        leaderboardCommands.clear();
    }

    private static void removeCommandLabels(CommandMap commandMap, Command command) {
        Map<String, Command> knownCommands = commandMap.getKnownCommands();
        // Paper's forwarding map exposes a stream iterator that cannot remove entries.
        List<String> labels = knownCommands.entrySet().stream()
                .filter(entry -> entry.getValue() == command)
                .map(Map.Entry::getKey).toList();
        for (String label : labels) {
            knownCommands.remove(label);
        }
    }

    static Command createLeaderboardCommand(String name, List<String> aliases, boolean highest,
                                            StreakCommands streakCommands) {
        Command command = new Command(name, highest ? "Shows highest login streaks" : "Shows login streak leaderboard",
                "/" + name, aliases) {
            @Override
            public boolean execute(@NotNull CommandSender sender, @NotNull String commandLabel,
                                   @NotNull String @NotNull [] args) {
                if (!testPermissionSilent(sender)) {
                    sender.sendMessage(Component.text("You do not have permission to use this command."));
                    return true;
                }
                return streakCommands.handleLeaderboard(sender, highest);
            }
        };
        command.setPermission("shamplugin.streak");
        return command;
    }

    private String configuredLeaderboardName(String key, String fallback) {
        String path = "axrewards.login-streaks.commands." + key + ".command";
        String configured = getConfig().getString(path, fallback);
        if (normalizeCommandLabel(configured) == null) {
            getLogger().warning("Invalid command label for '" + key + "'; using '" + fallback + "'.");
        }
        return configuredLeaderboardName(getConfig(), key, fallback);
    }

    static String configuredLeaderboardName(FileConfiguration config, String key, String fallback) {
        String path = "axrewards.login-streaks.commands." + key + ".command";
        String name = normalizeCommandLabel(config.getString(path, fallback));
        return name == null ? fallback : name;
    }

    static List<String> configuredLeaderboardAliases(FileConfiguration config, String key, String defaultAlias,
                                                       String name, List<String> commandNames,
                                                       Predicate<String> commandIsRegistered) {
        String path = "axrewards.login-streaks.commands." + key + ".aliases";
        List<String> configured = config.contains(path) ? config.getStringList(path) : List.of(defaultAlias);
        return configured.stream().map(Manager::normalizeCommandLabel).filter(Objects::nonNull)
                .filter(alias -> !alias.equals(name) && !commandNames.contains(alias))
                .filter(alias -> !commandIsRegistered.test(alias)).distinct().toList();
    }

    static String normalizeCommandLabel(String value) {
        if (value == null) return null;
        String label = value.trim().toLowerCase(Locale.ROOT);
        while (label.startsWith("/")) label = label.substring(1);
        return label.matches("[a-z0-9._-]+") ? label : null;
    }

    public static Manager getInstance() {
        return instance;
    }

    private void warnOptionalFeatureLoadFailure(String featureName, Throwable t) {
        String message = "❌ Failed to enable " + featureName + ": " + t.getMessage();
        if (isLikelyOriginalJarIssue(t)) {
            message += " | This usually means the unshaded original plugin jar was deployed. Use the built ShamPlugin jar, not the original-* jar.";
        }
        getLogger().log(Level.WARNING, message, t);
    }

    private boolean isLikelyOriginalJarIssue(Throwable t) {
        try {
            String location = String.valueOf(getClass().getProtectionDomain().getCodeSource().getLocation());
            return location.contains("original-");
        } catch (Exception ignored) {
            return t instanceof NoClassDefFoundError || t instanceof ClassNotFoundException;
        }
    }
}