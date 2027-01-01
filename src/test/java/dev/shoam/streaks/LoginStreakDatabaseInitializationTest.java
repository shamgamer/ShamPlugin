package dev.shoam.streaks;

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.Server;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static dev.shoam.PluginTestSupport.proxy;
import static org.junit.jupiter.api.Assertions.*;

class LoginStreakDatabaseInitializationTest {
    @TempDir Path directory;

    @Test
    void initializesWalReaderAndClosesBothConnections() throws Exception {
        var manager = manager();
        try {
            assertTrue(manager.init());
            assertTrue(manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).isEmpty());
            try (var check = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("streaks.db"));
                 var statement = check.createStatement(); var result = statement.executeQuery("PRAGMA journal_mode")) {
                assertTrue(result.next());
                assertEquals("wal", result.getString(1));
            }
        } finally {
            manager.shutdown();
        }
        assertNull(connectionField(manager, "connection"));
        assertNull(connectionField(manager, "leaderboardReader"));
    }

    @Test
    void shutdownPersistsQueuedWritesAndRejectsNewSubmissions() throws Exception {
        var manager = manager();
        var release = new CountDownLatch(1);
        CompletableFuture<Void> shutdown = null;
        try {
            assertTrue(manager.init());
            var entered = new CountDownLatch(1);
            ((ExecutorService) connectionField(manager, "dbExecutor")).execute(() -> {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Executor blocker timed out");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(ex);
                }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var admin = manager.setStreakAsync(UUID.randomUUID(), "Admin", 42, true);
            var claim = manager.processClaimAsync(UUID.randomUUID(), "Claim", true);
            shutdown = CompletableFuture.runAsync(manager::shutdown);
            var timer = (ScheduledThreadPoolExecutor) connectionField(manager, "refreshTimer");
            assertTrue(timer.awaitTermination(5, TimeUnit.SECONDS), "Shutdown must stop the timer before draining DB writes");
            assertThrows(ExecutionException.class,
                    () -> manager.setStreakAsync(UUID.randomUUID(), "Late", 99, true).get(5, TimeUnit.SECONDS));
            release.countDown();
            assertEquals(42, admin.get(5, TimeUnit.SECONDS).current);
            claim.get(5, TimeUnit.SECONDS);
            shutdown.get(5, TimeUnit.SECONDS);
            try (var check = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("streaks.db"));
                 var statement = check.createStatement();
                 var rows = statement.executeQuery("SELECT username, current_streak FROM streaks ORDER BY username")) {
                assertTrue(rows.next());
                assertEquals("Admin", rows.getString(1));
                assertEquals(42, rows.getInt(2));
                assertTrue(rows.next());
                assertEquals("Claim", rows.getString(1));
                assertEquals(1, rows.getInt(2));
                assertFalse(rows.next());
            }
        } finally {
            release.countDown();
            if (shutdown != null) shutdown.get(5, TimeUnit.SECONDS);
            manager.shutdown();
        }
    }

    @Test
    void timeoutLeavesDatabaseCloseQueued() throws Exception {
        var manager = manager();
        assertTrue(manager.init());
        var executor = (ExecutorService) connectionField(manager, "dbExecutor");
        var release = new CompletableFuture<Void>();
        executor.execute(release::join);
        try {
            CompletableFuture.runAsync(() -> manager.shutdownWithin(10)).get(2, TimeUnit.SECONDS);
            assertTrue(executor.isShutdown());
        } finally {
            release.complete(null);
        }
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        assertNull(connectionField(manager, "connection"));
        assertNull(connectionField(manager, "leaderboardReader"));
    }

    @Test
    void failedSchemaInitializationClosesOpenedWriterAndReportsFailure() throws Exception {
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("streaks.db"));
             var statement = database.createStatement()) {
            statement.execute("CREATE TABLE streaks (uuid TEXT PRIMARY KEY)");
        }
        var manager = manager();
        try {
            assertFalse(manager.init());
            assertNull(connectionField(manager, "connection"));
            assertNull(connectionField(manager, "leaderboardReader"));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void walRefusalIsExplicitAndReaderCannotWrite() throws Exception {
        try (var memory = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            var error = assertThrows(IllegalStateException.class, () -> LoginStreakManager.enableWal(memory));
            assertTrue(error.getMessage().contains("WAL"));
        }
        try (var db = new StreakTestDatabase(directory, null); var statement = db.reader.createStatement()) {
            assertThrows(java.sql.SQLException.class, () -> statement.executeUpdate("DELETE FROM streaks"));
        }
    }

    private LoginStreakManager manager() {
        var config = new YamlConfiguration();
        var logger = Logger.getLogger("streak-init-test");
        logger.setUseParentHandlers(false);
        BukkitScheduler scheduler = proxy(BukkitScheduler.class, (method, args) -> {
                    if (!method.getName().equals("runTask")) throw new AssertionError(method.getName());
                    ((Runnable) args[1]).run();
                    return null;
                });
        Server server = proxy(Server.class,
                (method, args) -> switch (method.getName()) {
                    case "getScheduler" -> scheduler;
                    case "getOnlinePlayers" -> java.util.List.of();
                    default -> throw new AssertionError(method.getName());
                });
        Plugin plugin = proxy(Plugin.class,
                (method, args) -> switch (method.getName()) {
                    case "getConfig" -> config;
                    case "getLogger" -> logger;
                    case "getDataFolder" -> directory.toFile();
                    case "getServer" -> server;
                    default -> throw new AssertionError(method.getName());
                });
        return new LoginStreakManager(plugin, null, null, null, Clock.systemUTC(), 60_000L);
    }

    private Object connectionField(LoginStreakManager manager, String name) throws Exception {
        var field = LoginStreakManager.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(manager);
    }
}
