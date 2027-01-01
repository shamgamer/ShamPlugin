package dev.shoam;

import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitScheduler;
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
import java.util.UUID;

import static dev.shoam.PluginTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock(BUKKIT_STATE)
class UpdateLoginNotifierTest {
    @TempDir Path directory;
    TestPlugin plugin;
    UpdateLoginNotifier notifier;
    Player player;
    Object previousServer;
    boolean online = true, op = true;
    final List<Runnable> delayed = new ArrayList<>();
    final List<String> messages = new ArrayList<>();
    final List<Long> delays = new ArrayList<>();

    @BeforeEach void configure() throws Exception {
        previousServer = field(Bukkit.class, "server").get(null);
        plugin = plugin(directory);
        plugin.setUpdateAvailable("28.0.0", "Update to 28.0.0");
        notifier = new UpdateLoginNotifier(plugin);
        var scheduler = proxy(BukkitScheduler.class, (m, a) -> {
            if (!m.getName().equals("runTaskLater")) throw new UnsupportedOperationException(m.getName());
            delayed.add((Runnable) a[1]);
            delays.add((Long) a[2]);
            return null;
        });
        var server = proxy(Server.class, (m, a) -> {
            if (m.getName().equals("getScheduler")) return scheduler;
            throw new UnsupportedOperationException(m.getName());
        });
        field(Bukkit.class, "server").set(null, server);
        player = proxy(Player.class, (m, a) -> switch (m.getName()) {
            case "isOp" -> op;
            case "isOnline" -> online;
            case "getUniqueId" -> new UUID(0, 1);
            case "sendMessage" -> { messages.add((String) a[0]); yield null; }
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    @AfterEach void restore() throws Exception { field(Bukkit.class, "server").set(null, previousServer); }

    @Test void disconnectedOperatorIsRetriedOnNextLogin() {
        join();
        online = false;
        delayed.removeFirst().run();
        assertTrue(messages.isEmpty());

        online = true;
        join();
        assertEquals(1, delayed.size());
        delayed.removeFirst().run();
        assertEquals(List.of("§eUpdate to 28.0.0"), messages);
        join();
        assertTrue(delayed.isEmpty());
    }

    @Test void deliversOnlyOnceWhenMultipleJoinsAreQueued() {
        join();
        join();
        while (!delayed.isEmpty()) delayed.removeFirst().run();
        assertEquals(List.of("§eUpdate to 28.0.0"), messages);
        join();
        assertTrue(delayed.isEmpty());
    }

    @Test void deliversAgainForANewVersion() {
        join();
        delayed.removeFirst().run();
        plugin.setUpdateAvailable("28.1.0", "Update to 28.1.0");
        join();
        delayed.removeFirst().run();
        assertEquals(List.of("§eUpdate to 28.0.0", "§eUpdate to 28.1.0"), messages);
        join();
        assertTrue(delayed.isEmpty());
    }

    @Test void staleTaskCannotSuppressNotificationForANewVersion() {
        join();
        plugin.setUpdateAvailable("28.1.0", "Update to 28.1.0");
        join();
        delayed.removeFirst().run();
        assertTrue(messages.isEmpty());
        delayed.removeFirst().run();
        assertEquals(List.of("§eUpdate to 28.1.0"), messages);
        join();
        assertTrue(delayed.isEmpty());
    }

    @Test void changingOrClearingUpdateWithoutAnotherJoinCancelsPendingMessage() {
        join();
        plugin.setUpdateAvailable("28.1.0", "Update to 28.1.0");
        delayed.removeFirst().run();
        join();
        plugin.clearUpdateAvailable();
        delayed.removeFirst().run();
        assertTrue(messages.isEmpty());
    }

    @Test void periodicNoticeAndQueuedLoginShareDeliveryState() {
        join();
        notifier.sendOnce(player, plugin.availableUpdate());
        delayed.removeFirst().run();
        notifier.sendOnce(player, plugin.availableUpdate());
        assertEquals(1, messages.size());
    }

    @Test void respectsConfiguredDelay() {
        plugin.getConfig().set("update-checker.notify-ops-on-login-delay-ticks", 80L);
        join();
        assertEquals(List.of(80L), delays);
        assertTrue(messages.isEmpty());
        delayed.removeFirst().run();
        assertEquals(1, messages.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "non-op", "no-update", "blank-message"})
    void skipsIneligibleNotifications(String reason) {
        switch (reason) {
            case "disabled" -> plugin.getConfig().set("update-checker.notify-ops-on-login", false);
            case "non-op" -> op = false;
            case "no-update" -> plugin.clearUpdateAvailable();
            case "blank-message" -> plugin.setUpdateAvailable("28.0.0", " ");
        }
        join();
        assertTrue(delayed.isEmpty());
        assertTrue(messages.isEmpty());
    }

    void join() { notifier.onJoin(joinEvent(player)); }
}