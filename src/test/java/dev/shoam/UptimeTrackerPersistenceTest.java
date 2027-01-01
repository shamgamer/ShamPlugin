package dev.shoam;

import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.scheduler.BukkitScheduler;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.LogRecord;

import static dev.shoam.PluginTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class UptimeTrackerPersistenceTest {
    @Test void discardsFutureSessionsAndClipsAnIntervalAfterClockRollback() throws Exception {
        Path file = directory.resolve("uptime.yml");
        Files.writeString(file, history(900, false) + "- start: " + (now + 400000) + "\n  end: " + (now + 500000));
        var summary = tracker().getSummary("alltime");
        var intervals = YamlConfiguration.loadConfiguration(file.toFile()).getMapList("intervals");
        assertEquals(1, intervals.size());
        assertTrue((long) intervals.getFirst().get("end") <= System.currentTimeMillis());
        assertTrue(summary.percent() <= 100);
    }

    @TempDir Path directory;
    final long now = System.currentTimeMillis();

    @Test void discardedFutureSessionDoesNotExtendAnOlderRun() throws Exception {
        Files.writeString(directory.resolve("uptime.yml"), history(60, false)
                + "- start: " + (now + 60_000) + "\n  end: " + (now + 65_000)
                + "\nrunningSince: " + (now - 5_000) + "\n");
        assertEquals(60, tracker().getSummary("alltime").uptimeSeconds());
    }

    String history(int seconds, boolean legacy) {
        return (legacy ? "" : "alltime:\n  trackedSince: " + (now - 600_000) + "\n")
                + "intervals:\n- start: " + (now - 600_000) + "\n  end: " + (now - 600_000 + seconds * 1000L) + "\n";
    }

    @Test
    void retainedHistoryBoundsBothSidesOfThePercentageAfterRestart() throws Exception {
        long day = TimeUnit.DAYS.toMillis(1);
        Files.writeString(directory.resolve("uptime.yml"), """
                alltime:
                  trackedSince: %d
                intervals:
                - start: %d
                  end: %d
                - start: %d
                  end: %d
                """.formatted(now - 100 * day, now - 100 * day, now - 20 * day, now - 10 * day, now));
        var plugin = plugin(directory);
        plugin.getConfig().set("uptime.retention-days", 7);
        var tracker = new UptimeTracker(plugin);
        for (String period : List.of("alltime", "30d", "365d")) {
            var summary = tracker.getSummary(period);
            assertEquals(604800, summary.possibleSeconds());
            assertEquals(100, summary.percent(), 0.01);
        }
        assertTrue(tracker().getSummary("alltime").trackedSince().toEpochMilli() >= now - 7 * day);
    }

    @Test
    void fractionsFromSeparateIntervalsAccumulateBeforeRounding() throws Exception {
        Files.writeString(directory.resolve("uptime.yml"), """
                intervals:
                - start: %d
                  end: %d
                - start: %d
                  end: %d
                """.formatted(now - 10000, now - 9300, now - 5000, now - 4300));
        assertEquals(1, tracker().getSummary("alltime").uptimeSeconds());
    }

    UptimeTracker tracker() throws Exception {
        var plugin = plugin(directory);
        plugin.getConfig().set("uptime.retention-days", -1);
        return new UptimeTracker(plugin);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "", " \n# empty\n", "intervals: [", "intervals: wrong",
            "runningSince: 100", "intervals: [{}]", "intervals: [{start: 42, end: broken}]",
            "intervals: [{start: 42, end: 20}]"})
    void restoresBackupsWithoutRotatingThem(String main) throws Exception {
        if (!main.equals("missing")) Files.writeString(directory.resolve("uptime.yml"), main);
        for (int i = 1; i <= 3; i++) Files.writeString(directory.resolve("uptime.yml.bak" + i), history(300 / i, false));
        var tracker = tracker();
        assertEquals(300, tracker.getSummary("alltime").uptimeSeconds());
        for (int i = 1; i <= 3; i++) assertEquals(history(300 / i, false), Files.readString(directory.resolve("uptime.yml.bak" + i)));
        assertEquals(300, new UptimeTracker(plugin(directory)).getSummary("alltime").uptimeSeconds());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "# empty\n", "intervals: ["})
    void skipsInvalidBackupsAndAcceptsLegacyHistory(String bad) throws Exception {
        Files.writeString(directory.resolve("uptime.yml.bak1"), bad);
        Files.writeString(directory.resolve("uptime.yml.bak2"), history(300, true));
        Files.writeString(directory.resolve("uptime.yml.bak3"), history(100, false));
        assertEquals(300, tracker().getSummary("alltime").uptimeSeconds());
        assertEquals(bad, Files.readString(directory.resolve("uptime.yml.bak1")));
        assertEquals(history(300, true), Files.readString(directory.resolve("uptime.yml.bak2")));
    }

    @Test
    void missingRetentionSettingKeepsRecoveredHistoryIndefinitely() throws Exception {
        Files.writeString(directory.resolve("uptime.yml"), "runningSince: 1234\n");
        Files.writeString(directory.resolve("uptime.yml.bak1"),
                "intervals: [{start: 1600000000000, end: 1600000012000}]\n");
        assertEquals(12, new UptimeTracker(plugin(directory)).getSummary("alltime").uptimeSeconds());
    }

    @Test
    void validMainIncludingEmptyHistoryTakesPrecedence() throws Exception {
        Files.writeString(directory.resolve("uptime.yml.valid.tmp"), history(200, false));
        Files.writeString(directory.resolve("uptime.yml.bak1"), history(300, false));
        Files.writeString(directory.resolve("uptime.yml"), history(60, true));
        assertEquals(60, tracker().getSummary("alltime").uptimeSeconds());
        Files.writeString(directory.resolve("uptime.yml"), "intervals: []\n");
        assertEquals(0, tracker().getSummary("alltime").uptimeSeconds());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void salvagesValidIntervalsFromAMalformedMain(boolean hasBackup) throws Exception {
        String main = history(60, true) + "- start: " + (now - 10_000) + "\n  end: malformed\n"
                + "runningSince: " + (now - 5_000) + "\n";
        Files.writeString(directory.resolve("uptime.yml"), main);
        if (hasBackup) Files.writeString(directory.resolve("uptime.yml.bak1"), history(30, false));

        assertEquals(60, tracker().getSummary("alltime").uptimeSeconds());
        assertEquals(60, tracker().getSummary("alltime").uptimeSeconds());
        try (var files = Files.newDirectoryStream(directory, "uptime.yml.corrupt-*")) {
            assertEquals(main, Files.readString(files.iterator().next()));
        }
        if (hasBackup) assertEquals(history(30, false), Files.readString(directory.resolve("uptime.yml.bak1")));
    }

    @Test void damagedSessionRecoversFromBackupAndSurvivesRotation() throws Exception {
        Path main = directory.resolve("uptime.yml");
        String prefix = """
                intervals:
                - start: 1600000000000
                  end: 1600000060000
                - start: 1600000100000
                  end: """;
        Files.writeString(main, prefix + " broken\nrunningSince: 1600086600000\n");
        Files.writeString(directory.resolve("uptime.yml.bak1"), prefix + " broken\n");
        String backup = prefix + " 1600086500000\n";
        Files.writeString(directory.resolve("uptime.yml.bak2"), backup);

        var tracker = tracker();
        assertEquals(86_460, tracker.getSummary("alltime").uptimeSeconds());
        assertEquals(backup, Files.readString(directory.resolve("uptime.yml.bak2")));
        var executor = new ControlledExecutor("terminated");
        set(tracker, "saveExecutor", executor);
        for (int i = 0; i < 3; i++) {
            queueSave(tracker);
            executor.tasks.getLast().run();
        }
        assertEquals(86_460, tracker().getSummary("alltime").uptimeSeconds());
        for (int i = 1; i <= 3; i++) {
            assertEquals(Files.readString(main), Files.readString(directory.resolve("uptime.yml.bak" + i)));
        }
    }

    @Test void partialRecoveryKeepsNewSessionsWithoutDoubleCountingOrRestoringTrimmedTime() throws Exception {
        String shared = "- start: " + (now - 300_000) + "\n  end: " + (now - 240_000) + "\n";
        Files.writeString(directory.resolve("uptime.yml"), history(60, false) + shared
                + "- start: " + (now - 100_000) + "\n  end: broken\n"
                + "- start: " + (now - 40_000) + "\n  end: " + (now - 10_000) + "\n");
        Files.writeString(directory.resolve("uptime.yml.bak1"), history(30, false) + shared
                + "- start: " + (now - 100_000) + "\n  end: " + (now - 70_000) + "\n"
                + "- start: " + (now - 900_000) + "\n  end: " + (now - 800_000) + "\n");
        assertEquals(180, tracker().getSummary("alltime").uptimeSeconds());
        assertEquals(4, YamlConfiguration.loadConfiguration(directory.resolve("uptime.yml").toFile())
                .getMapList("intervals").size());
    }

    @Test void partialRecoveryIgnoresAnUnrelatedSnapshot() throws Exception {
        Files.writeString(directory.resolve("uptime.yml"), history(60, true) + "- start: invalid\n");
        Files.writeString(directory.resolve("uptime.yml.bak1"),
                "intervals: [{start: 1600000000000, end: 1600000012000}]\n");
        assertEquals(60, tracker().getSummary("alltime").uptimeSeconds());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "", "intervals: ["})
    void newerBackupBeatsStaleTempAndSurvivesRotation(String main) throws Exception {
        if (!main.equals("missing")) Files.writeString(directory.resolve("uptime.yml"), main);
        Path tmp = Files.writeString(directory.resolve("uptime.yml.stale.tmp"), history(60, false));
        Files.setLastModifiedTime(tmp, java.nio.file.attribute.FileTime.fromMillis(now - 360_000));
        Files.writeString(directory.resolve("uptime.yml.bak1"), history(300, false));

        var tracker = tracker();
        assertEquals(300, tracker.getSummary("alltime").uptimeSeconds());
        var executor = new ControlledExecutor("terminated");
        set(tracker, "saveExecutor", executor);
        for (int i = 0; i < 3; i++) {
            queueSave(tracker);
            executor.tasks.getLast().run();
        }
        assertEquals(300, tracker().getSummary("alltime").uptimeSeconds());
    }

    @Test
    void tempRecoveryRejectsEmptyDocumentsAndKeepsPriorityOverBackups() throws Exception {
        Files.writeString(directory.resolve("uptime.yml.empty.tmp"), "# empty\n");
        Files.writeString(directory.resolve("uptime.yml.bak1"), history(300, false));
        assertEquals(300, tracker().getSummary("alltime").uptimeSeconds());
        Files.delete(directory.resolve("uptime.yml"));
        Files.writeString(directory.resolve("uptime.yml.valid.tmp"), history(200, false));
        assertEquals(200, tracker().getSummary("alltime").uptimeSeconds());
    }

    @ParameterizedTest
    @ValueSource(strings = {"intervals: [", "intervals: wrong"})
    void corruptMainRecoversOldTempBeforeCleanup(String main) throws Exception {
        Files.writeString(directory.resolve("uptime.yml"), main);
        Path tmp = Files.writeString(directory.resolve("uptime.yml.valid.tmp"), history(120, false));
        Files.setLastModifiedTime(tmp, java.nio.file.attribute.FileTime.fromMillis(now - 360_000));
        assertEquals(120, tracker().getSummary("alltime").uptimeSeconds());
        assertFalse(Files.exists(tmp));
        assertEquals(120, tracker().getSummary("alltime").uptimeSeconds(), "after restart");
    }

    @Test
    void firstInstallationCreatesHistoryWithoutWarnings() throws Exception {
        var plugin = plugin(directory);
        List<LogRecord> records = new ArrayList<>();
        plugin.getLogger().addHandler(new Handler() {
            @Override public void publish(LogRecord record) { records.add(record); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        assertEquals(0, new UptimeTracker(plugin).getSummary("alltime").uptimeSeconds());
        assertTrue(Files.isRegularFile(directory.resolve("uptime.yml")));
        assertTrue(records.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retainsRecoveredHistoryWhenRepairCannotReplaceMain(boolean hasTemp) throws Exception {
        // A nonempty directory blocks replacement on both Unix and Windows without OS permission assumptions.
        Files.createDirectory(directory.resolve("uptime.yml"));
        Files.writeString(directory.resolve("uptime.yml/keep"), "block replacement");
        Files.writeString(directory.resolve("uptime.yml.bak1"), history(300, false));
        Path temp = directory.resolve("uptime.yml.valid.tmp");
        if (hasTemp) Files.writeString(temp, history(420, false));
        assertEquals(hasTemp ? 420 : 300, tracker().getSummary("alltime").uptimeSeconds());
        if (hasTemp) assertEquals(history(420, false), Files.readString(temp));
        assertEquals(history(300, false), Files.readString(directory.resolve("uptime.yml.bak1")));
        assertTrue(Files.exists(directory.resolve("uptime.yml/keep")));
    }

    @Test void failedRecoveryPreservesBackupsUntilAValidMainHasBeenWritten() throws Exception {
        Path main = directory.resolve("uptime.yml");
        Files.createDirectory(main);
        Files.writeString(main.resolve("keep"), "block replacement");
        for (int i = 1; i <= 3; i++) Files.writeString(directory.resolve("uptime.yml.bak" + i), history(300 / i, false));

        var tracker = tracker();
        assertEquals(300, tracker.getSummary("alltime").uptimeSeconds());
        var executor = new ControlledExecutor("terminated");
        set(tracker, "saveExecutor", executor);
        for (int i = 0; i < 3; i++) {
            queueSave(tracker);
            executor.tasks.getLast().run();
        }
        // Allow replacement, leaving an invalid file where the blocked main was.
        Files.move(main, directory.resolve("blocked"));
        Files.writeString(main, "intervals: [");
        queueSave(tracker);
        executor.tasks.getLast().run();
        for (int i = 1; i <= 3; i++) assertEquals(history(300 / i, false),
                Files.readString(directory.resolve("uptime.yml.bak" + i)));
        assertEquals(300, tracker().getSummary("alltime").uptimeSeconds());

        String restored = Files.readString(main);
        queueSave(tracker);
        executor.tasks.getLast().run();
        assertEquals(restored, Files.readString(directory.resolve("uptime.yml.bak1")));
        assertEquals(history(300, false), Files.readString(directory.resolve("uptime.yml.bak2")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"terminated", "timeout", "interrupted"})
    void lateQueuedWriterCannotReplaceFinalSaveEvenIfShutdownDoesNotDrain(String mode) throws Exception {
        var tracker = runningTracker();
        var executor = new ControlledExecutor(mode);
        set(tracker, "saveExecutor", executor);
        queueSave(tracker);
        assertEquals(1, executor.tasks.size());
        try {
            tracker.stop();
            assertEquals(mode.equals("interrupted"), Thread.currentThread().isInterrupted());
        } finally {
            // The interrupted case deliberately sets the JUnit worker's flag. Clear it before the next test.
            //noinspection ResultOfMethodCallIgnored
            Thread.interrupted();
        }
        assertEquals(!mode.equals("terminated"), executor.forced);
        String finalYaml = Files.readString(directory.resolve("uptime.yml"));
        assertFalse(YamlConfiguration.loadConfiguration(directory.resolve("uptime.yml").toFile()).contains("runningSince"));
        assertTrue(tracker.getSummary("alltime").uptimeSeconds() >= 179);
        // Deliberately execute the stale task even after shutdownNow: interruption is not a write barrier.
        executor.tasks.getFirst().run();
        tracker.stop();
        assertEquals(finalYaml, Files.readString(directory.resolve("uptime.yml")));
    }

    @Test
    void heartbeatSerializesInTheWriterUsingAnIsolatedSnapshot() throws Exception {
        var tracker = runningTracker();
        var executor = new ControlledExecutor("terminated");
        set(tracker, "saveExecutor", executor);
        queueSave(tracker);
        var cfg = (YamlConfiguration) get(tracker, "cfg");
        var update = UptimeTracker.class.getDeclaredMethod("updateLastIntervalEndInMemory", long.class);
        update.setAccessible(true);
        update.invoke(tracker, now);
        assertEquals(now, cfg.getMapList("intervals").getLast().get("end"));
        executor.tasks.getFirst().run();
        var saved = YamlConfiguration.loadConfiguration(directory.resolve("uptime.yml").toFile());
        assertEquals(now - 120_000, saved.getMapList("intervals").getLast().get("end"));
        tracker.stop();
    }

    @Test
    void activeWriterCompletesBeforeFinalSaveWithoutDeadlockingTrackerMonitor() throws Exception {
        var plugin = plugin(directory);
        var tracker = runningTracker(plugin);
        var executor = new ControlledExecutor("terminated");
        set(tracker, "saveExecutor", executor);
        queueSave(tracker);
        assertEquals(1, executor.tasks.size());
        var active = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closing = new CountDownLatch(1);
        // stop marks the tracker closing before cancelling its scheduled flush and taking the write lock.
        set(tracker, "flushTaskId", 1);
        var scheduler = proxy(BukkitScheduler.class, (m, args) -> {
            assertEquals("cancelTask", m.getName());
            assertEquals(1, args[0]);
            closing.countDown();
            return null;
        });
        set(plugin, "server", proxy(Server.class, (m, args) -> {
            assertEquals("getScheduler", m.getName());
            return scheduler;
        }));
        // Pause real I/O after the async writer passed its closing check and acquired the write lock.
        set(tracker, "dataFile", new java.io.File(directory.resolve("uptime.yml").toString()) {
            final AtomicBoolean first = new AtomicBoolean(true);
            @Override public @NotNull Path toPath() {
                if (first.compareAndSet(true, false)) {
                    active.countDown();
                    try { assertTrue(release.await(10, TimeUnit.SECONDS), "The fixture never released the write"); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                }
                return super.toPath();
            }
        });
        var writer = new FutureTask<>(executor.tasks.getFirst(), null);
        var stop = new FutureTask<>(tracker::stop, null);
        try {
            Thread.ofPlatform().daemon().start(writer);
            assertTrue(active.await(5, TimeUnit.SECONDS), "The queued write never reached disk");
            Thread.ofPlatform().daemon().start(stop);
            assertTrue(closing.await(5, TimeUnit.SECONDS), "Shutdown could not acquire the tracker monitor");
            assertFalse(stop.isDone());
            release.countDown();
            writer.get(5, TimeUnit.SECONDS);
            stop.get(5, TimeUnit.SECONDS);
            assertFalse(YamlConfiguration.loadConfiguration(directory.resolve("uptime.yml").toFile()).contains("runningSince"));
            assertTrue(tracker.getSummary("alltime").uptimeSeconds() >= 179);
            assertEquals(now - 120_000, YamlConfiguration.loadConfiguration(directory.resolve("uptime.yml.bak1").toFile()).getLong("runningSince"));
        } finally {
            release.countDown();
            writer.cancel(true);
            stop.cancel(true);
        }
    }

    @Test void heartbeatTrimsExpiredHistoryBeforeShutdown() throws Exception {
        var plugin = plugin(directory);
        var tracker = runningTracker(plugin);
        try {
            plugin.getConfig().set("uptime.retention-days", 1);
            var cfg = (YamlConfiguration) get(tracker, "cfg");
            long old = now - TimeUnit.DAYS.toMillis(3);
            cfg.set("alltime.trackedSince", old);
            cfg.set("intervals", List.of(Map.of("start", old, "end", old + 1000), cfg.getMapList("intervals").getFirst()));
            var flush = UptimeTracker.class.getDeclaredMethod("periodicFlush");
            flush.setAccessible(true);
            flush.invoke(tracker);
            assertEquals(1, cfg.getMapList("intervals").size());
            assertTrue(cfg.getLong("alltime.trackedSince") >= now - TimeUnit.DAYS.toMillis(1));
        } finally { tracker.stop(); }
    }

    private void queueSave(UptimeTracker tracker) throws ReflectiveOperationException {
        var save = UptimeTracker.class.getDeclaredMethod("saveConfigAsync");
        save.setAccessible(true);
        save.invoke(tracker);
    }

    UptimeTracker runningTracker() throws Exception {
        return runningTracker(plugin(directory));
    }

    UptimeTracker runningTracker(TestPlugin plugin) throws Exception {
        plugin.getConfig().set("uptime.retention-days", -1);
        var tracker = new UptimeTracker(plugin);
        long heartbeat = now - 120_000;
        var cfg = (YamlConfiguration) get(tracker, "cfg");
        cfg.loadFromString(history(60, false));
        // This run began three minutes ago and its most recent persisted heartbeat was two minutes ago.
        cfg.set("intervals", List.of(new java.util.HashMap<>(Map.of("start", now - 180_000, "end", heartbeat))));
        cfg.set("runningSince", heartbeat);
        set(tracker, "lastSeenMs", heartbeat);
        ((AtomicBoolean) get(tracker, "started")).set(true);
        return tracker;
    }

    static final class ControlledExecutor extends AbstractExecutorService {
        final List<Runnable> tasks = new ArrayList<>();
        final String mode;
        boolean shutdown, forced;
        ControlledExecutor(String mode) { this.mode = mode; }
        @Override public void execute(@NotNull Runnable task) { tasks.add(task); }
        @Override public void shutdown() { shutdown = true; }
        @Override public @NotNull List<Runnable> shutdownNow() { forced = true; return List.of(); }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown && mode.equals("terminated"); }
        @Override public boolean awaitTermination(long timeout, @NotNull TimeUnit unit) throws InterruptedException {
            if (mode.equals("interrupted")) throw new InterruptedException("test interruption");
            return isTerminated();
        }
    }
}
