package dev.shoam;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.PluginCommandYamlParser;
import org.bukkit.command.SimpleCommandMap;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dev.shoam.PluginTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock(BUKKIT_STATE)
class CommandsRoutingTest {
    @TempDir Path directory;
    Object previous;
    @BeforeEach void configure() throws Exception {
        previous = field(Manager.class, "instance").get(null);
        var plugin = plugin(directory);
        field(Manager.class, "instance").set(null, plugin);
        plugin.getConfig().set("map.url", "https://example.invalid/map");
        plugin.getConfig().set("help.entries", List.of(Map.of("command", "/one"), Map.of("command", "/two")));
        plugin.getConfig().set("help.max-per-line", 1);
        plugin.getConfig().set("help.lines-per-page", 1);
        plugin.getConfig().set("help.show-help-hint", false);
    }
    @AfterEach void restore() throws Exception { field(Manager.class, "instance").set(null, previous); }

    @ParameterizedTest
    @ValueSource(strings = {"map", "servermap", "worldmap", "shamplugin:map", "shamplugin:servermap", "shamplugin:worldmap",
            "help", "commands", "shamplugin:help", "shamplugin:commands"})
    void routesCanonicalAliasesAndNamespacedLabelsAndPreservesPermissions(String label) {
        String canonical = label.contains("map") ? "map" : "help";
        List<String> messages = new ArrayList<>();
        CommandSender sender = sender(true, messages);
        assertTrue(new Commands().onCommand(sender, command(canonical), label, new String[]{"2"}));
        assertTrue(messages.stream().anyMatch(s -> s.contains(canonical.equals("map") ? "https://example.invalid/map" : "Page 2 of 2")));
        if (canonical.equals("help")) {
            assertTrue(messages.stream().anyMatch(s -> s.contains("/two")));
            assertFalse(messages.stream().anyMatch(s -> s.contains("/one")));
        }
        messages.clear();
        assertTrue(new Commands().onCommand(sender(false, messages), command(canonical), label, new String[0]));
        assertEquals(1, messages.size());
        assertTrue(messages.getFirst().contains("permission"));
    }

    @Test void helpOmitsDisabledLeaderboard() {
        var config = Manager.getInstance().getConfig();
        config.set("help.entries", List.of(Map.of("command", "/streaktop")));
        config.set("axrewards.login-streaks.commands.streaktop.command", "/TopDays");
        var messages = new ArrayList<String>();
        new Commands().onCommand(sender(true, messages), command("help"), "help", new String[0]);
        assertFalse(messages.stream().anyMatch(line -> line.contains("/topdays") || line.contains("streaktop")));
    }

    @Test void placeholderFailureDoesNotInterruptShutdown() throws Exception {
        var plugin = Manager.getInstance();
        set(plugin, "unregisterRewardPlaceholders", (Runnable) () -> { throw new NoClassDefFoundError("PlaceholderAPI"); });
        plugin.onDisable();
        assertNull(Manager.getInstance());
    }

    @Test void routesUppercaseCanonicalCommandName() {
        var messages = new ArrayList<String>();
        assertTrue(new Commands().onCommand(sender(true, messages), command("MAP"), "anything", new String[0]));
        assertTrue(messages.stream().anyMatch(message -> message.contains("https://example.invalid/map")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"help", "commands", "shamplugin:help", "shamplugin:commands"})
    void paginationPreservesInvokedLabel(String label) {
        Manager.getInstance().getConfig().set("help.entries", List.of(
                Map.of("command", "/one"), Map.of("command", "/two"), Map.of("command", "/three")));
        var messages = new ArrayList<Component>();
        Player player = proxy(Player.class, (m, a) -> switch (m.getName()) {
            case "hasPermission" -> true;
            case "sendMessage" -> { if (a[0] instanceof Component c) messages.add(c); yield null; }
            default -> throw new UnsupportedOperationException(m.getName());
        });
        new Commands().onCommand(player, command("help"), label, new String[]{"2"});
        for (int page : new int[]{1, 3}) assertTrue(messages.stream().anyMatch(c ->
                RewardReminderTest.hasClick(c, ClickEvent.runCommand("/" + label + " " + page))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void featureTogglesControlRegistrationsWithoutRemovingOtherPluginsCommands(boolean enabled) throws Exception {
        var plugin = (TestPlugin) Manager.getInstance();
        PluginDescriptionFile description;
        try (var descriptor = getClass().getResourceAsStream("/plugin.yml")) {
            assertNotNull(descriptor, "Missing plugin.yml");
            description = new PluginDescriptionFile(descriptor);
        }
        set(plugin, "description", description);
        set(plugin, "pluginMeta", description);
        var pm = proxy(PluginManager.class, (m, a) -> switch (m.getName()) {
            case "isPluginEnabled" -> false;
            case "getPlugin", "registerEvents" -> null;
            default -> throw new AssertionError(m);
        });
        var scheduler = proxy(BukkitScheduler.class, (m, a) -> {
            if (m.getName().equals("runTaskAsynchronously")) return null;
            throw new AssertionError(m);
        });
        var server = proxy(Server.class, (m, a) -> {
            if (m.getName().equals("getPluginManager")) return pm;
            throw new AssertionError(m);
        });
        // Use Paper's real registration logic with a command map whose iterator cannot remove entries.
        //noinspection UnstableApiUsage
        var commandMap = new SimpleCommandMap(server, new StreamIteratorMap<>());
        server = proxy(Server.class, (m, a) -> switch (m.getName()) {
            case "getCommandMap" -> commandMap;
            case "getPluginManager" -> pm;
            case "getScheduler" -> scheduler;
            case "getBukkitVersion" -> "1.21.11-R0.1-SNAPSHOT";
            case "getVersion" -> "Paper 1.21.11";
            default -> throw new AssertionError(m);
        });
        Object oldServer = field(Bukkit.class, "server").get(null);
        try {
            set(plugin, "server", server);
            field(Bukkit.class, "server").set(null, server);
            for (Command cmd : PluginCommandYamlParser.parse(plugin)) plugin.commands.put(cmd.getName(), (PluginCommand) cmd);
            commandMap.registerAll("shamplugin", new ArrayList<>(plugin.commands.values()));
            Command foreign = command("other");
            commandMap.getKnownCommands().put("map", foreign);
            commandMap.getKnownCommands().put("commands", foreign);
            for (String key : List.of("uptime.enabled", "discord alerts.enabled", "update-checker.enabled",
                    "axrewards.login-streaks.enabled", "debug")) plugin.getConfig().set(key, false);
            for (String name : List.of("map", "help")) plugin.getConfig().set(name + ".enabled", enabled);
            plugin.onEnable();
            assertFalse(plugin.commands.get("streak").isRegistered());
            assertFalse(commandMap.getKnownCommands().containsValue(plugin.commands.get("streak")));
            for (String name : List.of("map", "help")) {
                var cmd = plugin.commands.get(name);
                assertEquals(enabled, cmd.isRegistered());
                if (enabled) assertInstanceOf(Commands.class, cmd.getExecutor());
                assertEquals(enabled, commandMap.getKnownCommands().containsValue(cmd));
                for (String label : List.of(name, "shamplugin:" + name)) {
                    if (commandMap.getCommand(label) != foreign) assertEquals(enabled ? cmd : null, commandMap.getCommand(label));
                }
            }
            assertSame(foreign, commandMap.getCommand("map"));
            assertSame(foreign, commandMap.getCommand("commands"));
        } finally { field(Bukkit.class, "server").set(null, oldServer); }
    }

    static Command command(String name) {
        return new Command(name) {
            @Override public boolean execute(@NotNull CommandSender sender, @NotNull String label,
                                             @NotNull String @NotNull [] args) { return false; }
        };
    }

    static CommandSender sender(boolean permitted, List<String> messages) {
        return proxy(CommandSender.class, (m, a) -> switch (m.getName()) {
            case "hasPermission" -> permitted;
            case "sendMessage" -> { messages.add((String) a[0]); yield null; }
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }
}