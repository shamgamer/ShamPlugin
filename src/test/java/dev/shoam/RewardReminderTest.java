package dev.shoam;

import dev.shoam.streaks.LoginStreakManager;
import me.clip.placeholderapi.PlaceholderAPIPlugin;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import me.clip.placeholderapi.expansion.manager.LocalExpansionManager;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.entity.Player;
import org.bukkit.event.Listener;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;

import static dev.shoam.PluginTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock(BUKKIT_STATE)
class RewardReminderTest {
    @TempDir Path directory;
    TestPlugin plugin;
    Player player;
    boolean online = true, permitted = true, dependencies = true;
    int placeholderQueries;
    String count = "2";
    Set<PermissionAttachmentInfo> permissions = Set.of();
    final List<Runnable> delayed = new ArrayList<>(), deliveries = new ArrayList<>();
    final List<Component> messages = new ArrayList<>();
    final List<Listener> listeners = new ArrayList<>();
    Object oldServer, oldPlaceholderPlugin, oldManager;

    @BeforeEach void configure() throws Exception {
        oldServer = field(Bukkit.class, "server").get(null);
        oldManager = field(Manager.class, "instance").get(null);
        plugin = plugin(directory);
        var pm = proxy(PluginManager.class, (m, a) -> switch (m.getName()) {
            case "isPluginEnabled" -> dependencies && ("PlaceholderAPI".equals(a[0]) || "AxRewards".equals(a[0]));
            case "registerEvents" -> { listeners.add((Listener) a[0]); yield null; }
            default -> throw new UnsupportedOperationException(m.getName());
        });
        var scheduler = proxy(BukkitScheduler.class, (m, a) -> switch (m.getName()) {
            case "runTaskLater" -> { delayed.add((Runnable) a[1]); yield null; }
            case "runTask" -> { deliveries.add((Runnable) a[1]); yield null; }
            case "runTaskAsynchronously" -> null; // Never perform compatibility network requests in a fixture.
            default -> throw new UnsupportedOperationException(m.getName());
        });
        var knownCommands = new HashMap<String, Command>();
        var commandMap = proxy(CommandMap.class, (m, a) -> {
            if (m.getName().equals("getKnownCommands")) return knownCommands;
            throw new UnsupportedOperationException(m.getName());
        });
        Server server = proxy(Server.class, (m, a) -> switch (m.getName()) {
            case "getCommandMap" -> commandMap;
            case "getPluginManager" -> pm;
            case "getScheduler" -> scheduler;
            case "getBukkitVersion" -> "1.21.11-R0.1-SNAPSHOT";
            case "getVersion" -> "Paper 1.21.11";
            case "isPrimaryThread" -> true;
            default -> throw new UnsupportedOperationException(m.getName());
        });
        field(Bukkit.class, "server").set(null, server);
        set(plugin, "server", server);

        oldPlaceholderPlugin = field(PlaceholderAPIPlugin.class, "instance").get(null);
        var papi = allocate(PlaceholderAPIPlugin.class);
        var expansions = allocate(LocalExpansionManager.class);
        var expansion = new PlaceholderExpansion() {
            @Override public @NotNull String getIdentifier() { return "axrewards"; }
            @Override public @NotNull String getAuthor() { return "test"; }
            @Override public @NotNull String getVersion() { return "test"; }
            @Override public String onRequest(@Nullable OfflinePlayer player, @NotNull String parameters) {
                placeholderQueries++;
                assertEquals("collectable", parameters);
                return count;
            }
        };
        set(expansions, "expansions", new HashMap<>(java.util.Map.of("axrewards", expansion)));
        set(expansions, "expansionsLock", new ReentrantLock());
        set(papi, "localExpansionManager", expansions);
        field(PlaceholderAPIPlugin.class, "instance").set(null, papi);

        player = proxy(Player.class, (m, a) -> switch (m.getName()) {
            case "isOnline" -> online;
            case "hasPermission" -> permitted;
            case "getUniqueId" -> new UUID(0, 1);
            case "getName" -> "Player";
            case "getEffectivePermissions" -> permissions;
            case "sendMessage" -> { messages.add((Component) a[0]); yield null; }
            default -> throw new UnsupportedOperationException(m.getName());
        });
        plugin.getConfig().set("axrewards.login-reminder.message-single", "<count> reward / <stk> days / <cmd>");
        plugin.getConfig().set("axrewards.login-reminder.message-multiple", "<count> rewards / <stk> days / <cmd>");
    }

    @AfterEach void restore() throws Exception {
        field(Bukkit.class, "server").set(null, oldServer);
        field(PlaceholderAPIPlugin.class, "instance").set(null, oldPlaceholderPlugin);
        field(Manager.class, "instance").set(null, oldManager);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registersAndDeliversWithDisabledStreaksOrFailedDatabase(boolean failedDatabase) throws Exception {
        for (String key : List.of("discord alerts.enabled", "update-checker.enabled", "uptime.enabled", "map.enabled", "help.enabled")) {
            plugin.getConfig().set(key, false);
        }
        plugin.getConfig().set("debug", false);
        plugin.getConfig().set("axrewards.login-streaks.enabled", failedDatabase);
        if (failedDatabase) {
            Path file = Files.writeString(directory.resolve("not-a-directory"), "block database creation");
            set(plugin, "dataFolder", file.toFile());
        }
        try {
            plugin.onEnable();
            assertNull(get(plugin, "streakManager"));
            assertEquals(1, listeners.size());
            assertInstanceOf(LoginRewardReminder.class, listeners.getFirst());
            join((LoginRewardReminder) listeners.getFirst());
            deliver();
            assertMessage("2 rewards / 0 days / /daily");
        } finally { plugin.onDisable(); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void skipsLookupWhenTemplateOmitsStreakWhetherManagerExists(boolean managerExists) throws Exception {
        var manager = recordingManager();
        plugin.getConfig().set("axrewards.login-reminder.message-multiple", "<count> rewards: <cmd>");
        join(new LoginRewardReminder(plugin, managerExists ? manager : null));
        deliver();
        assertEquals(0, manager.lookups);
        assertMessage("2 rewards: /daily");
        assertTrue(hasClick(messages.getFirst(), ClickEvent.runCommand("/daily")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rendersActualStreakOrZeroOnLookupFailure(boolean fail) throws Exception {
        var manager = recordingManager();
        join(new LoginRewardReminder(plugin, manager));
        delayed.removeFirst().run();
        assertEquals(1, manager.lookups);
        assertTrue(deliveries.isEmpty());
        if (fail) manager.result.completeExceptionally(new IllegalStateException("database unavailable"));
        else manager.result.complete(7);
        deliveries.removeFirst().run();
        assertMessage("2 rewards / " + (fail ? 0 : 7) + " days / /daily");
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "permission", "dependencies", "zero", "invalid", "override"})
    void preservesExistingReminderGates(String gate) {
        switch (gate) {
            case "disabled" -> plugin.getConfig().set("axrewards.login-reminder.enabled", false);
            case "permission" -> permitted = false;
            case "dependencies" -> dependencies = false;
            case "zero" -> count = "0";
            case "invalid" -> count = "not a number";
            case "override" -> permissions = Set.of(new PermissionAttachmentInfo(player, "shamplugin.streaks.notify.2", null, true));
        }
        join(new LoginRewardReminder(plugin, null));
        if (!delayed.isEmpty()) delayed.removeFirst().run();
        assertTrue(deliveries.isEmpty());
        assertTrue(messages.isEmpty());
    }

    @Test void unavailableRewardOverrideUsesSingleMessage() {
        permissions = Set.of(new PermissionAttachmentInfo(player, "shamplugin.streaks.notify.1", null, true));
        join(new LoginRewardReminder(plugin, null));
        deliver();
        assertMessage("1 reward / 0 days / /daily");
    }

    @ParameterizedTest
    @ValueSource(strings = {"disconnect-before-placeholder", "disable-before-placeholder", "disable-before-completion",
            "disconnect-before-delivery", "disable-before-delivery", "revoke-before-delivery"})
    void ignoresDisconnectedPlayersAndDisabledPlugins(String stage) throws Exception {
        var manager = recordingManager();
        join(new LoginRewardReminder(plugin, manager));
        if (stage.equals("disconnect-before-placeholder")) online = false;
        if (stage.equals("disable-before-placeholder")) set(plugin, "isEnabled", false);
        delayed.removeFirst().run();
        if (stage.endsWith("before-placeholder")) {
            assertEquals(0, placeholderQueries);
            assertEquals(0, manager.lookups);
        } else {
            if (stage.equals("disable-before-completion")) set(plugin, "isEnabled", false);
            manager.result.complete(7);
            if (stage.equals("disable-before-completion")) assertTrue(deliveries.isEmpty());
            else {
                if (stage.startsWith("disconnect")) online = false;
                else if (stage.startsWith("revoke")) permitted = false;
                else set(plugin, "isEnabled", false);
                deliveries.removeFirst().run();
            }
        }
        assertTrue(messages.isEmpty());
    }

    @Test void invalidSoundDoesNotInterruptDelivery() {
        plugin.getConfig().set("axrewards.login-reminder.sound.enabled", true);
        plugin.getConfig().set("axrewards.login-reminder.sound.name", "bad sound!");
        join(new LoginRewardReminder(plugin, null));
        deliver();
        assertMessage("2 rewards / 0 days / /daily");
    }

    void join(LoginRewardReminder listener) { listener.onJoin(joinEvent(player)); }
    void deliver() { delayed.removeFirst().run(); deliveries.removeFirst().run(); }
    void assertMessage(String expected) {
        assertEquals(1, messages.size());
        assertEquals(expected, PlainTextComponentSerializer.plainText().serialize(messages.getFirst()));
    }
    static boolean hasClick(Component component, ClickEvent expected) {
        return expected.equals(component.clickEvent()) || component.children().stream().anyMatch(child -> hasClick(child, expected));
    }
    static RecordingManager recordingManager() throws Exception {
        var manager = allocate(RecordingManager.class);
        manager.result = new CompletableFuture<>();
        return manager;
    }
    static final class RecordingManager extends LoginStreakManager {
        int lookups;
        CompletableFuture<Integer> result;
        private RecordingManager() { super(null); }
        @Override public CompletableFuture<Integer> getCurrentStreakAsync(UUID uuid, String username, Player player) {
            lookups++;
            return result;
        }
    }
}