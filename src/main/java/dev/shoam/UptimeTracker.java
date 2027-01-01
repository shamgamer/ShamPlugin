package dev.shoam;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.*;
import java.time.temporal.WeekFields;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;

/**
 * UptimeTracker - hardened implementation:
 * - Atomic writes only (tmp + move) + rolling backups
 * - Recovery from tmp / backups if main file is missing/empty/invalid
 * - Persist heartbeat (runningSince) together with interval end updates
 * - Coalesced async saves (latest snapshot wins) to prevent backlog

 * Config keys:
 * uptime:
 *   flush-interval-seconds: 30
 *   retention-days: -1   # -1 = keep forever
 *   merge-gap-ms: 1000
 */
public class UptimeTracker {
    private final JavaPlugin plugin;
    private final File dataFile;

    private final Path bak1;
    private final Path bak2;
    private final Path bak3;

    private YamlConfiguration cfg;

    // keys in the YAML
    private static final String KEY_RUNNING_SINCE = "runningSince";        // heartbeat / lastSeen epoch millis
    private static final String KEY_ALLTIME_SINCE = "alltime.trackedSince"; // epoch millis
    private static final String KEY_INTERVALS = "intervals";               // list of maps {start: <ms>, end: <ms>}

    // runtime state (last seen timestamp while running; -1 when stopped)
    private volatile long lastSeenMs = -1L;
    private int flushTaskId = -1;
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closing = new AtomicBoolean(false);
    // Background writes must never acquire the tracker monitor while holding this lock.
    private final Object writeLock = new Object();
    // Guarded by writeLock after startup. In-memory recovery can succeed while replacement fails.
    private boolean mainHistoryValid;

    // Single-threaded executor for async writes (coalesced)
    private final ExecutorService saveExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "sham-UptimeSave");
        t.setDaemon(true);
        return t;
    });

    // Coalescing saver state
    private final AtomicBoolean saveScheduled = new AtomicBoolean(false);
    private final AtomicReference<YamlConfiguration> pendingSave = new AtomicReference<>();

    // defaults (overridable via config)
    private static final int DEFAULT_FLUSH_SECONDS = 30;
    private static final int DEFAULT_RETENTION_DAYS = -1;
    private static final long DEFAULT_MERGE_GAP_MS = 1000L;

    public UptimeTracker(JavaPlugin plugin) {
        this.plugin = plugin;
        this.dataFile = new File(plugin.getDataFolder(), "uptime.yml");

        Path parent = plugin.getDataFolder().toPath();
        this.bak1 = parent.resolve("uptime.yml.bak1");
        this.bak2 = parent.resolve("uptime.yml.bak2");
        this.bak3 = parent.resolve("uptime.yml.bak3");

        File dataDir = plugin.getDataFolder();
        if (!dataDir.exists()) {
            boolean ok = dataDir.mkdirs();
            if (!ok) {
                plugin.getLogger().warning("Could not create plugin data folder: " + dataDir.getAbsolutePath());
            }
        }

        loadConfigRobust();
    }

    private File[] tempFiles() {
        File[] files = plugin.getDataFolder().listFiles((dir, name) ->
                name.startsWith(dataFile.getName() + ".") && name.endsWith(".tmp"));
        return files == null ? new File[0] : files;
    }

    private List<File> recoveryCandidates() {
        var candidates = new ArrayList<>(Arrays.asList(tempFiles()));
        candidates.sort(Comparator.comparingLong(File::lastModified).reversed());
        candidates.addAll(List.of(bak1.toFile(), bak2.toFile(), bak3.toFile()));
        return candidates;
    }

    private YamlConfiguration recoverHistory() {
        // Compare the newest valid temp with the first valid backup in rotation order.
        File source = null;
        YamlConfiguration history = null;
        for (File file : recoveryCandidates()) {
            if (!file.isFile() || file.length() == 0) continue;
            boolean temp = file.getName().endsWith(".tmp");
            if (temp && source != null) continue;
            var candidate = tryLoadYaml(file);
            if (!isConfigSane(candidate)) continue;
            if (source == null || file.lastModified() > source.lastModified()) {
                source = file;
                history = candidate;
            }
            if (!temp) break;
        }
        if (source == null) return null;
        try {
            if (source.getName().endsWith(".tmp")) replaceMain(source.toPath());
            else writeAtomicYamlSnapshot(history.saveToString(), false);
            plugin.getLogger().warning("[Uptime] Recovered uptime.yml from " + source.getName());
        } catch (IOException | SecurityException e) {
            plugin.getLogger().log(Level.WARNING, "[Uptime] Could not restore " + source.getName()
                    + ". Keeping recovered history in memory.", e);
        }
        return history;
    }

    private void cleanupLeftoverTempFiles() {
        long cutoff = System.currentTimeMillis() - Duration.ofMinutes(5).toMillis();
        for (File tmp : tempFiles()) {
            try {
                if (Files.getLastModifiedTime(tmp.toPath()).toMillis() < cutoff) Files.deleteIfExists(tmp.toPath());
            } catch (IOException | SecurityException ignored) {}
        }
    }

    /**
     * Robust load:
     * - Salvage the main file, then compare temporary snapshots with rolling backups.
     * - Normalize/repair intervals and persist if changes are needed.
     */
    private void loadConfigRobust() {
        // Ensure parent directory exists
        try {
            Files.createDirectories(plugin.getDataFolder().toPath());
        } catch (Exception ignored) {}

        YamlConfiguration loaded = dataFile.exists() ? tryLoadYaml(dataFile) : null;
        boolean restored = false;
        if (isConfigSane(loaded)) {
            mainHistoryValid = true;
            // Only discard old snapshots once a valid main file has been read.
            cleanupLeftoverTempFiles();
        } else {
            if (salvageIntervals(loaded)) {
                quarantineCorruptMain();
                cfg = loaded;
                repairNormalizeInMemory();
                saveConfigAtomicSync(false);
                plugin.getLogger().warning("[Uptime] Recovered valid intervals from the invalid uptime history.");
                return;
            }
            if (dataFile.exists()) {
                plugin.getLogger().warning("[Uptime] uptime.yml is invalid. Attempting recovery...");
            }
            loaded = recoverHistory();
            restored = loaded != null;
        }

        if (!isConfigSane(loaded)) {
            // Quarantine corrupt file so we don't destroy evidence, then start fresh.
            quarantineCorruptMain();
            cfg = new YamlConfiguration();
            cfg.set(KEY_INTERVALS, new ArrayList<Map<String, Object>>());
            cfg.set(KEY_ALLTIME_SINCE, System.currentTimeMillis());
            saveConfigAtomicSync();
            return;
        }

        cfg = loaded;

        if (repairNormalizeInMemory()) saveConfigAtomicSync(!restored);
    }

    private YamlConfiguration tryLoadYaml(File file) {
        try {
            YamlConfiguration yc = new YamlConfiguration();
            yc.load(file);
            return yc;
        } catch (IOException | InvalidConfigurationException e) {
            plugin.getLogger().log(Level.WARNING, "[Uptime] Failed to load YAML: " + file.getName(), e);
            return null;
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "[Uptime] Unexpected error loading YAML: " + file.getName(), e);
            return null;
        }
    }

    private boolean isConfigSane(YamlConfiguration yc) {
        if (yc == null || !(yc.get(KEY_INTERVALS) instanceof List<?> intervals)) return false;
        if (!intervals.stream().allMatch(UptimeTracker::isValidInterval)) return false;
        // Legacy histories can omit trackedSince, but a malformed value is not a valid backup.
        return !yc.contains(KEY_ALLTIME_SINCE) || hasValidTrackingStart(yc);
    }

    private static boolean isValidInterval(Object item) {
        if (!(item instanceof Map<?, ?> interval)) return false;
        long start = toLong(interval.get("start"));
        return start >= 0 && toLong(interval.get("end")) >= start;
    }

    private static boolean hasValidTrackingStart(YamlConfiguration yc) {
        return (yc.isLong(KEY_ALLTIME_SINCE) || yc.isInt(KEY_ALLTIME_SINCE))
                && yc.getLong(KEY_ALLTIME_SINCE) >= 0;
    }

    private boolean salvageIntervals(YamlConfiguration main) {
        if (main == null || !(main.get(KEY_INTERVALS) instanceof List<?> intervals)) return false;
        var valid = new ArrayList<>(main.getMapList(KEY_INTERVALS));
        valid.removeIf(item -> !isValidInterval(item));
        if (valid.isEmpty()) return false;
        if (valid.size() != intervals.size()) {
            // A discarded session's heartbeat must not extend a different run.
            main.set(KEY_RUNNING_SINCE, null);
            recoverMissingIntervals(main, valid);
        }
        main.set(KEY_INTERVALS, valid);
        if (!hasValidTrackingStart(main)) main.set(KEY_ALLTIME_SINCE, null);
        return true;
    }

    private void recoverMissingIntervals(YamlConfiguration main, List<Map<?, ?>> valid) {
        long since = hasValidTrackingStart(main) ? main.getLong(KEY_ALLTIME_SINCE) : -1;
        Set<Long> starts = new HashSet<>();
        for (var interval : main.getMapList(KEY_INTERVALS)) {
            starts.add(toLong(interval.get("start")));
        }
        for (File file : recoveryCandidates()) {
            if (!file.isFile() || file.length() == 0) continue;
            var history = tryLoadYaml(file);
            if (!isConfigSane(history)) continue;
            var saved = history.getMapList(KEY_INTERVALS);
            // Ignore snapshots from an unrelated history. A damaged end may still have a valid start.
            if ((since < 0 || history.getLong(KEY_ALLTIME_SINCE, -1) != since)
                    && saved.stream().noneMatch(item -> starts.contains(toLong(item.get("start"))))) continue;
            // Normalization merges overlapping sessions and enforces the current retention policy.
            for (var interval : saved) {
                long start = Math.max(since, toLong(interval.get("start")));
                long end = toLong(interval.get("end"));
                if (end > start) valid.add(Map.of("start", start, "end", end));
            }
        }
    }

    private void quarantineCorruptMain() {
        try {
            Path parent = dataFile.toPath().getParent();
            if (parent == null) return;

            String ts = String.valueOf(System.currentTimeMillis());
            Path quarantined = parent.resolve("uptime.yml.corrupt-" + ts);
            Files.move(dataFile.toPath(), quarantined, StandardCopyOption.REPLACE_EXISTING);
            plugin.getLogger().warning("[Uptime] Quarantined corrupt uptime.yml to: " + quarantined.getFileName());
        } catch (Exception ignored) {
        }
    }

    // ------------------------- Saving (atomic only) -------------------------

    private synchronized void saveConfigAtomicSync() {
        saveConfigAtomicSync(true);
    }

    private synchronized void saveConfigAtomicSync(boolean rotateBackups) {
        try {
            String yaml = cfg.saveToString();
            writeAtomicYamlSnapshot(yaml, rotateBackups);
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "[Uptime] Failed to create/save YAML snapshot synchronously", e);
        }
    }

    private synchronized void saveConfigAsync() {
        if (closing.get() || !plugin.isEnabled()) {
            saveConfigAtomicSync();
            return;
        }
        // History entries are immutable after publication; the next heartbeat replaces the last map.
        var snapshot = new YamlConfiguration();
        snapshot.set(KEY_INTERVALS, cfg.getList(KEY_INTERVALS));
        snapshot.set(KEY_ALLTIME_SINCE, cfg.get(KEY_ALLTIME_SINCE));
        snapshot.set(KEY_RUNNING_SINCE, cfg.get(KEY_RUNNING_SINCE));
        pendingSave.set(snapshot);
        scheduleWriter();
    }

    private void scheduleWriter() {
        if (!saveScheduled.compareAndSet(false, true)) return;
        try {
            saveExecutor.submit(this::runCoalescedWriter);
        } catch (RejectedExecutionException ex) {
            saveScheduled.set(false);
            if (!closing.get()) plugin.getLogger().log(Level.WARNING, "[Uptime] Save rejected", ex);
        }
    }

    private void runCoalescedWriter() {
        try {
            YamlConfiguration snapshot;
            while (!closing.get() && (snapshot = pendingSave.getAndSet(null)) != null) {
                try {
                    String yaml = snapshot.saveToString();
                    synchronized (writeLock) {
                        if (closing.get()) break;
                        writeAtomicYamlSnapshot(yaml);
                    }
                } catch (Exception ex) {
                    plugin.getLogger().log(Level.WARNING, "[Uptime] Failed to save uptime.yml asynchronously", ex);
                }
            }
        } finally {
            saveScheduled.set(false);
            if (!closing.get() && pendingSave.get() != null) scheduleWriter();
        }
    }

    /**
     * Write the YAML snapshot to a tmp file and move into place (atomic where supported).
     * Also rotates backups (best-effort) before replacing the main file.
     */
    private void writeAtomicYamlSnapshot(String yamlDump) throws IOException {
        writeAtomicYamlSnapshot(yamlDump, true);
    }

    private void writeAtomicYamlSnapshot(String yamlDump, boolean rotateBackups) throws IOException {
        synchronized (writeLock) {
            Path parent = dataFile.toPath().getParent();
            if (parent == null) parent = plugin.getDataFolder().toPath();
            Files.createDirectories(parent);

            // Create a unique temp file in same directory.
            Path tmp = Files.createTempFile(parent, dataFile.getName() + ".", ".tmp");

            // Write tmp (UTF-8) + force to disk.
            try (BufferedWriter out = new BufferedWriter(
                    new OutputStreamWriter(
                            Files.newOutputStream(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING),
                            StandardCharsets.UTF_8))) {
                out.write(yamlDump);
                out.flush();
            } catch (IOException writeEx) {
                try { Files.deleteIfExists(tmp); } catch (Exception ignored) {}
                throw writeEx;
            }

            // fsync temp file
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                ch.force(true);
            } catch (Exception ignored) {
            }

            if (!Files.exists(tmp) || Files.size(tmp) == 0) {
                throw new IOException("Temporary file missing/empty after write: " + tmp);
            }

            // Rotate backups best-effort (do not fail the save if backups fail)
            if (rotateBackups && mainHistoryValid) rotateBackupsBestEffort();

            try {
                replaceMain(tmp);
            } catch (Exception ex) {
                try { Files.deleteIfExists(tmp); } catch (Exception ignored) {}
                throw ex;
            }
        }
    }

    private void replaceMain(Path tmp) throws IOException {
        try {
            Files.move(tmp, dataFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            Files.move(tmp, dataFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        mainHistoryValid = true;
    }

    private void rotateBackupsBestEffort() {
        try {
            Path main = dataFile.toPath();
            if (!Files.exists(main) || Files.size(main) == 0) return;

            // bak3 <- bak2
            try {
                if (Files.exists(bak3)) Files.deleteIfExists(bak3);
                if (Files.exists(bak2)) Files.move(bak2, bak3, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception ignored) {}

            // bak2 <- bak1
            try {
                if (Files.exists(bak2)) Files.deleteIfExists(bak2);
                if (Files.exists(bak1)) Files.move(bak1, bak2, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception ignored) {}

            // bak1 <- main (copy)
            try {
                Files.copy(main, bak1, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            } catch (Exception ignored) {}
        } catch (Exception ignored) {
        }
    }

    // ------------------------- Interval helpers -------------------------

    @SuppressWarnings("unchecked")
    private synchronized List<Map<String, Object>> getIntervalsMutable() {
        List<Map<String, Object>> list = (List<Map<String, Object>>) (List<?>) cfg.getMapList(KEY_INTERVALS);
        return new ArrayList<>(list);
    }

    /**
     * Normalize/repair intervals in cfg (in-memory) and return whether changes were applied.
     */
    private synchronized boolean repairNormalizeInMemory() {
        boolean changed = false;

        if (!cfg.contains(KEY_INTERVALS) || !(cfg.get(KEY_INTERVALS) instanceof List)) {
            cfg.set(KEY_INTERVALS, new ArrayList<Map<String, Object>>());
            changed = true;
        }

        long now = System.currentTimeMillis();

        // Parse intervals, drop malformed, normalize end>=start.
        List<Map<String, Object>> raw = getIntervalsMutable();
        List<Interval> parsed = new ArrayList<>(raw.size());
        for (Map<String, Object> m : raw) {
            if (m == null) { changed = true; continue; }
            long s = toLong(m.get("start"));
            long e = toLong(m.get("end"));
            if (s < 0 || s > now) {
                cfg.set(KEY_RUNNING_SINCE, null);
                changed = true;
                continue;
            }
            if (e > now) { e = now; changed = true; }
            if (e < s) { e = s; changed = true; }
            parsed.add(new Interval(s, e));
        }

        // Crash recovery using persisted heartbeat (runningSince)
        // If server crashed, KEY_RUNNING_SINCE likely remains set. Ensure last interval end >= that heartbeat.
        long heartbeat = cfg.getLong(KEY_RUNNING_SINCE, -1L);
        if (heartbeat > 0 && heartbeat <= now && !parsed.isEmpty()) {
            parsed.sort(Comparator.comparingLong(i -> i.start));
            Interval last = parsed.getLast();
            if (heartbeat >= last.start && heartbeat > last.end) {
                last.end = heartbeat;
                changed = true;
            }
        }

        // Merge + trim
        long minKeepEnd = retentionCutoff(now);
        long mergeGapMs = getMergeGapMs();

        parsed.sort(Comparator.comparingLong(i -> i.start));
        List<Interval> out = new ArrayList<>();
        for (Interval iv : parsed) {
            if (iv.end < minKeepEnd) {
                changed = true;
                continue;
            }
            if (iv.start < minKeepEnd) {
                iv.start = minKeepEnd;
                changed = true;
            }
            if (out.isEmpty()) {
                out.add(iv);
            } else {
                Interval last = out.getLast();
                if (iv.start <= last.end || iv.start <= last.end + mergeGapMs) {
                    long newEnd = Math.max(last.end, iv.end);
                    if (newEnd != last.end) changed = true;
                    last.end = newEnd;
                } else {
                    out.add(iv);
                }
            }
        }

        // Persist the coverage boundary so increasing retention cannot restore discarded history.
        long since = cfg.getLong(KEY_ALLTIME_SINCE, -1L);
        if (since < 0 || since > now || since < minKeepEnd) {
            long start = since < 0 || since > now ? (out.isEmpty() ? now : out.getFirst().start) : since;
            cfg.set(KEY_ALLTIME_SINCE, Math.max(start, minKeepEnd));
            changed = true;
        }

        // Write back normalized list
        List<Map<String, Object>> saveList = new ArrayList<>(out.size());
        for (Interval iv : out) {
            Map<String, Object> m = new HashMap<>();
            m.put("start", iv.start);
            m.put("end", iv.end);
            saveList.add(m);
        }

        // Sorting alone can change which interval receives the next heartbeat.
        if (changed || !saveList.equals(raw)) {
            cfg.set(KEY_INTERVALS, saveList);
            changed = true;
        }

        return changed;
    }

    private synchronized void appendInterval(long startMs, long endMs) {
        if (endMs < startMs) endMs = startMs;

        List<Map<String, Object>> intervals = getIntervalsMutable();
        Map<String, Object> entry = new HashMap<>();
        entry.put("start", startMs);
        entry.put("end", endMs);
        intervals.add(entry);

        cfg.set(KEY_INTERVALS, intervals);

        // Save the new interval even if normalization makes no further changes.
        repairNormalizeInMemory();
        saveConfigAsync();
    }

    /**
     * Update last interval end in-memory (no save).
     */
    private synchronized void updateLastIntervalEndInMemory(long endMs) {
        List<Map<String, Object>> intervals = getIntervalsMutable();
        if (intervals.isEmpty()) {
            Map<String, Object> entry = new HashMap<>();
            entry.put("start", endMs);
            entry.put("end", endMs);
            intervals.add(entry);
            cfg.set(KEY_INTERVALS, intervals);
            return;
        }

        var last = new HashMap<>(intervals.getLast());
        last.put("end", endMs);
        intervals.set(intervals.size() - 1, last);
        cfg.set(KEY_INTERVALS, intervals);
    }

    // ------------------------- Lifecycle -------------------------

    public synchronized void start() {
        if (!started.compareAndSet(false, true)) return;
        closing.set(false);

        long now = System.currentTimeMillis();

        // Repair/normalize on start (also applies crash recovery using persisted heartbeat).
        boolean changed = repairNormalizeInMemory();
        if (changed) saveConfigAsync();

        // Append new interval for this run (end starts == start; will be extended by flushes).
        appendInterval(now, now);

        // Start heartbeat/lastSeen and persist it immediately.
        lastSeenMs = now;
        cfg.set(KEY_RUNNING_SINCE, lastSeenMs);
        saveConfigAsync();

        // Schedule periodic flush
        int flushIntervalSeconds = getFlushIntervalSeconds();
        if (flushIntervalSeconds < 1) flushIntervalSeconds = 1;
        long ticks = 20L * flushIntervalSeconds;

        flushTaskId = plugin.getServer().getScheduler()
                .scheduleSyncRepeatingTask(plugin, this::periodicFlush, ticks, ticks);
    }

    public synchronized void stop() {
        if (!started.compareAndSet(true, false)) return;
        closing.set(true);

        // cancel scheduled task if present
        if (flushTaskId != -1) {
            try {
                plugin.getServer().getScheduler().cancelTask(flushTaskId);
            } catch (Exception ignored) {
            }
            flushTaskId = -1;
        }

        long now = System.currentTimeMillis();

        // Finalize last interval end + clear heartbeat
        updateLastIntervalEndInMemory(now);
        lastSeenMs = -1L;
        cfg.set(KEY_RUNNING_SINCE, null);

        // Normalize/merge/trim one last time (in-memory)
        repairNormalizeInMemory();

        // Final synchronous atomic save (no non-atomic saves)
        saveConfigAtomicSync();

        // Pending writers skip on closing; the write lock serialized the final save with any active write.
        saveExecutor.shutdown();
        try {
            if (!saveExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                saveExecutor.shutdownNow();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            saveExecutor.shutdownNow();
        }
    }

    private synchronized void periodicFlush() {
        if (lastSeenMs <= 0) return;

        long now = System.currentTimeMillis();
        if (now < lastSeenMs) {
            repairNormalizeInMemory();
            appendInterval(now, now);
        }

        // Update interval end + heartbeat and save together.
        updateLastIntervalEndInMemory(now);
        lastSeenMs = now;
        cfg.set(KEY_RUNNING_SINCE, lastSeenMs);

        // Bound retained history during long runs without sorting intervals every heartbeat.
        long cutoff = retentionCutoff(now);
        if (cutoff > 0 && cfg.getLong(KEY_ALLTIME_SINCE) <= cutoff - Duration.ofHours(1).toMillis()) {
            repairNormalizeInMemory();
        }
        saveConfigAsync();
    }

    // ------------------------- Querying -------------------------

    private static String formatSeconds(long seconds) {
        long days = seconds / 86400;
        long hours = (seconds % 86400) / 3600;
        long mins = (seconds % 3600) / 60;
        long secs = seconds % 60;
        if (days > 0) return String.format("%dd %dh %dm %ds", days, hours, mins, secs);
        if (hours > 0) return String.format("%dh %dm %ds", hours, mins, secs);
        if (mins > 0) return String.format("%dm %ds", mins, secs);
        return String.format("%ds", secs);
    }

    /**
     * period: "day", "week", "month", "year", "all", "alltime"
     * rolling: "24h", "7d", "30d", "365d"
     */
    public synchronized UptimeSummary getSummary(String period) {
        long now = System.currentTimeMillis();
        ZoneId zone = ZoneId.systemDefault();
        ZonedDateTime nowZ = Instant.ofEpochMilli(now).atZone(zone);

        long trackedSince = Math.max(cfg.getLong(KEY_ALLTIME_SINCE, now), retentionCutoff(now));
        long windowStart;
        String label;

        switch (period.toLowerCase(Locale.ROOT)) {
            case "day": {
                windowStart = nowZ.toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli();
                label = "Today";
                break;
            }
            case "week": {
                WeekFields wf = WeekFields.ISO;
                LocalDate startOfWeek = nowZ.toLocalDate().with(wf.dayOfWeek(), 1);
                windowStart = startOfWeek.atStartOfDay(zone).toInstant().toEpochMilli();
                label = "This week";
                break;
            }
            case "month": {
                LocalDate startOfMonth = nowZ.toLocalDate().withDayOfMonth(1);
                windowStart = startOfMonth.atStartOfDay(zone).toInstant().toEpochMilli();
                label = "This month";
                break;
            }
            case "year": {
                LocalDate startOfYear = nowZ.toLocalDate().withDayOfYear(1);
                windowStart = startOfYear.atStartOfDay(zone).toInstant().toEpochMilli();
                label = "This year";
                break;
            }
            case "alltime": {
                windowStart = trackedSince;
                label = "All time";
                break;
            }

            case "24h": {
                windowStart = now - Duration.ofHours(24).toMillis();
                label = "Past 24 hours";
                break;
            }
            case "7d":
            case "7days":
            case "1week": {
                windowStart = now - Duration.ofDays(7).toMillis();
                label = "Past 7 days";
                break;
            }
            case "30d":
            case "30days":
            case "1month": {
                windowStart = now - Duration.ofDays(30).toMillis();
                label = "Past 30 days";
                break;
            }
            case "365d":
            case "365days":
            case "1year": {
                windowStart = now - Duration.ofDays(365).toMillis();
                label = "Past 365 days";
                break;
            }

            default:
                return null;
        }

        long start = Math.max(windowStart, trackedSince);
        long possibleMillis = Math.max(0L, now - start);
        long uptimeMillis = computeOverlapMillis(start, now);
        double percent = possibleMillis > 0 ? 100.0 * uptimeMillis / possibleMillis : 0.0;
        if (windowStart < trackedSince || period.equalsIgnoreCase("alltime")) {
            label += " (since " + Instant.ofEpochMilli(trackedSince).atZone(zone).toLocalDate() + ")";
        }
        return new UptimeSummary(label, uptimeMillis / 1000L, possibleMillis / 1000L, percent,
                Instant.ofEpochMilli(trackedSince));
    }

    /**
     * Sum stored intervals and live time before rounding to whole seconds.
     */
    private long computeOverlapMillis(long windowStartMs, long nowMs) {
        long total = 0L;
        long historyEnd = lastSeenMs > 0 ? Math.min(lastSeenMs, nowMs) : nowMs;

        List<Map<String, Object>> intervals = getIntervalsMutable();
        for (Map<String, Object> m : intervals) {
            if (m == null) continue;
            long s = toLong(m.get("start"));
            long e = toLong(m.get("end"));
            if (s < 0) continue;
            if (e < s) e = s;

            long overlapStart = Math.max(s, windowStartMs);
            long overlapEnd = Math.min(e, historyEnd);
            if (overlapStart < overlapEnd) {
                total += overlapEnd - overlapStart;
            }
        }

        // Add live uptime since last persisted end (lastSeenMs == last flush time).
        long ls = lastSeenMs;
        if (ls > 0 && ls < nowMs) {
            long overlapStart = Math.max(ls, windowStartMs);
            if (overlapStart < nowMs) {
                total += nowMs - overlapStart;
            }
        }

        return total;
    }

    // ------------------------- Utilities -------------------------

    private static long toLong(Object o) {
        if (o == null) return -1L;
        if (o instanceof Long || o instanceof Integer) return ((Number) o).longValue();
        try {
            return Long.parseLong(String.valueOf(o));
        } catch (Exception ignored) {
            return -1L;
        }
    }

    private int getConfigInt(String path, int fallback) {
        try {
            return plugin.getConfig().getInt(path, fallback);
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private int getFlushIntervalSeconds() {
        return getConfigInt("uptime.flush-interval-seconds", DEFAULT_FLUSH_SECONDS);
    }

    private long retentionCutoff(long now) {
        int days = getRetentionDays();
        if (days < 0 || days > now / Duration.ofDays(1).toMillis()) return 0L;
        return now - Duration.ofDays(Math.max(1, days)).toMillis();
    }

    private int getRetentionDays() {
        return getConfigInt("uptime.retention-days", DEFAULT_RETENTION_DAYS);
    }

    private long getMergeGapMs() {
        try {
            ConfigurationSection uptime = plugin.getConfig().getConfigurationSection("uptime");
            if (uptime == null) return DEFAULT_MERGE_GAP_MS;
            return uptime.getLong("merge-gap-ms", DEFAULT_MERGE_GAP_MS);
        } catch (Exception ignored) {
            return DEFAULT_MERGE_GAP_MS;
        }
    }

    private static class Interval {
        long start;
        long end;

        Interval(long s, long e) {
            this.start = s;
            this.end = e;
        }
    }

    // ------------------------- Summary + command -------------------------

    public record UptimeSummary(String label, long uptimeSeconds, long possibleSeconds, double percent,
                                Instant trackedSince) {
    }

    public static class UptimeCommand implements CommandExecutor, TabCompleter {
        private static final List<String> PERIOD_OPTIONS = List.of(
                "day", "week", "month", "year", "all", "alltime",
                "24h", "7d", "30d", "365d"
        );

        private final UptimeTracker tracker;

        public UptimeCommand(UptimeTracker tracker) {
            this.tracker = tracker;
        }

        @Override
        public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label,
                                 @NotNull String @NotNull [] args) {
            return handleCommand(sender, args);
        }

        public boolean handleCommand(@NotNull CommandSender sender, @NotNull String[] args) {
            if ((args.length == 0) || args[0].equalsIgnoreCase("all")) {
                sendSummary(sender, "day");
                sendSummary(sender, "week");
                sendSummary(sender, "month");
                sendSummary(sender, "year");
                sendSummary(sender, "alltime");
                sendSummary(sender, "24h");
                sendSummary(sender, "7d");
                sendSummary(sender, "30d");
                sendSummary(sender, "365d");
                return true;
            }

            String period = args[0].toLowerCase(Locale.ROOT);
            if (period.equals("d") || period.equals("today")) period = "day";
            if (period.equals("w")) period = "week";
            if (period.equals("m")) period = "month";
            if (period.equals("y")) period = "year";
            if (period.equals("alltime") || period.equals("a")) period = "alltime";
            if (period.equals("24") || period.equals("1d") || period.equals("past24") || period.equals("pastday")) period = "24h";
            if (period.equals("7") || period.equals("1w") || period.equals("past7") || period.equals("pastweek") || period.equals("1week")) period = "7d";
            if (period.equals("30") || period.equals("1m") || period.equals("past30") || period.equals("pastmonth") || period.equals("1month")) period = "30d";
            if (period.equals("365") || period.equals("1y") || period.equals("past365") || period.equals("pastyear") || period.equals("1year")) period = "365d";

            if (period.equals("help")) {
                sender.sendMessage("/sham uptime [day|week|month|year|all|alltime|24h|7d|30d|365d]");
                return true;
            }

            sendSummary(sender, period);
            return true;
        }

        @Override
        public List<String> onTabComplete(@NotNull CommandSender sender,
                                          @NotNull Command command,
                                          @NotNull String alias,
                                          @NotNull String @NotNull [] args) {
            if (args.length != 1) {
                return Collections.emptyList();
            }

            return completePeriods(args[0]);
        }

        public List<String> completePeriods(@NotNull String input) {
            String normalizedInput = input.toLowerCase(Locale.ROOT);
            List<String> matches = new ArrayList<>();

            for (String option : PERIOD_OPTIONS) {
                if (option.startsWith(normalizedInput)) {
                    matches.add(option);
                }
            }

            return matches;
        }

        private void sendSummary(CommandSender sender, String period) {
            UptimeSummary s = tracker.getSummary(period);
            if (s == null) {
                sender.sendMessage("§cUnknown period. Use day/week/month/year/all/alltime or 24h/7d/30d/365d");
                return;
            }
            String percentStr = String.format(Locale.ROOT, "%.2f", s.percent);
            sender.sendMessage("§6Uptime - " + s.label + ":");
            sender.sendMessage(" §7Up: §a" + formatSeconds(s.uptimeSeconds)
                    + " §7/ Since start: §a" + formatSeconds(s.possibleSeconds)
                    + " §7(" + percentStr + "%)");
        }
    }
}
