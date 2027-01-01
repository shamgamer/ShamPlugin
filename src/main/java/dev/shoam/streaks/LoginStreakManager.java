package dev.shoam.streaks;

import static dev.shoam.streaks.AsyncBatchResolver.LOOKUP_TIMEOUT_SECONDS;
import static dev.shoam.streaks.AsyncBatchResolver.bounded;

import com.google.gson.Gson;
import dev.shoam.streaks.StreakTargetResolver.BedrockIdentityResolver;
import org.bukkit.entity.Player;
import dev.shoam.NumericPermission;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.IntFunction;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class LoginStreakManager {

    @FunctionalInterface
    interface GraceOverrideResolver {
        CompletableFuture<Integer> resolveGraceOverride(UUID uuid, String username);
    }

    private static final Gson JSON = new Gson();
    private static final ZoneOffset GRACE_ZONE = ZoneOffset.UTC;
    private static final long MILLIS_THRESHOLD = 1_000_000_000_000L;
    private static final DateTimeFormatter GRACE_TIME_FORMAT = DateTimeFormatter.ofPattern("H:mm", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final Pattern DURATION_TOKEN = Pattern.compile("(\\d+)\\s*([smhdw])", Pattern.CASE_INSENSITIVE);
    private static final String GRACE_PERMISSION_PREFIX = "shamplugin.graces.";
    private static final int LEADERBOARD_CACHE_SIZE = 100;
    private static final int CURRENT_LEADERBOARD_PAGE_SIZE = 64;
    private static final int GRACE_LOOKUP_CONCURRENCY = 8;
    private static final int DEFAULT_PLAYER_CACHE_MAX_ENTRIES = 4096;
    static final String STREAK_TRANSFERS_SETTING = "axrewards.login-streaks.experimental-floodgate-streak-transfers";
    static final String STREAK_LINKING_TYPE_SETTING = "axrewards.login-streaks.streak-linking-type";
    static final Comparator<PlayerStreak> CURRENT_LEADERBOARD_ORDER = Comparator
            .comparingInt((PlayerStreak streak) -> streak.current)
            .reversed()
            .thenComparing(streak -> streak.username == null ? "" : streak.username, String.CASE_INSENSITIVE_ORDER);
    static final Comparator<PlayerStreak> HIGHEST_LEADERBOARD_ORDER = Comparator
            .comparingInt((PlayerStreak streak) -> streak.highest)
            .reversed()
            .thenComparing(streak -> streak.username == null ? "" : streak.username, String.CASE_INSENSITIVE_ORDER);

    private final Plugin plugin;
    private final ExecutorService dbExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "Sham-StreakDb");
        thread.setDaemon(true);
        return thread;
    });
    // All cache, cursor, and lookup-queue access is confined to dbExecutor.
    private final Map<UUID, PlayerStreak> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<UUID, CompletableFuture<ClaimResult>> pendingClaims = new LinkedHashMap<>();
    private final Map<String, CompletableFuture<Void>> nameTails = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<Void>> uuidTails = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<NameLookup> pendingNameLookups = new ConcurrentLinkedQueue<>();
    // Immutable copies for online menu reads; never wait for the database on the server thread.
    private final Map<UUID, RewardPreview> rewardPreviews = new ConcurrentHashMap<>();
    private final java.util.Set<UUID> previewRefreshes = ConcurrentHashMap.newKeySet();
    private final GraceOverrideResolver graceOverrideResolver;
    private final BedrockIdentityResolver bedrockIdentityResolver;
    private final Clock clock;
    private final long refreshTimeoutMillis;
    private final AtomicBoolean warnedAboutGraceResetTime = new AtomicBoolean();
    private boolean warnedAboutStreakLinkingType; // Accessed only by dbExecutor.
    private final ScheduledThreadPoolExecutor refreshTimer = new ScheduledThreadPoolExecutor(1, r -> {
        Thread thread = new Thread(r, "Sham-StreakRefreshTimeout");
        thread.setDaemon(true);
        return thread;
    });

    private Connection connection;
    private Connection leaderboardReader;
    private final LeaderboardCache currentLeaderboard = new LeaderboardCache();
    private final LeaderboardCache highestLeaderboard = new LeaderboardCache();
    private long leaderboardMutationVersion = 0L;
    private CurrentScan currentScan;
    private final ArrayDeque<GraceLookup> queuedGraceLookups = new ArrayDeque<>();
    private final Map<GraceLookup, Long> activeGraceLookups = new LinkedHashMap<>();
    private volatile boolean closed = false;

    private static final class LeaderboardCache {
        private List<PlayerStreak> rows;
        private long updatedAt;
        private long publishedVersion = -1;
        private long inFlightVersion;
        private long retryAt;
        private Throwable failure;
        private CompletableFuture<List<PlayerStreak>> inFlight;
    }

    enum StreakLinkingType {
        MERGE, HIGHEST, JAVA, BEDROCK, RESET
    }

    private record ProjectionSettings(long now, long graceCycle, long claimPeriodSeconds,
                                      boolean pause, int defaultGrace, long cycleSeconds, long anchorSeconds) {
        long cycleAt(long time) {
            return Math.floorDiv(time - anchorSeconds, cycleSeconds);
        }
    }

    private static final class CurrentScan {
        private final long startedAt;
        private final long mutationVersion;
        private final ProjectionSettings settings;
        private final PriorityQueue<PlayerStreak> top = new PriorityQueue<>(
                LEADERBOARD_CACHE_SIZE, CURRENT_LEADERBOARD_ORDER.reversed());
        private final List<CompletableFuture<Integer>> lookups = new ArrayList<>();
        private Map<UUID, Integer> onlineGraces = Map.of();
        private PreparedStatement statement;
        private ResultSet rows;
        private ScheduledFuture<?> timeout;
        private long lastProgress = System.nanoTime();
        private boolean exhausted;
        private boolean finished;

        private CurrentScan(long startedAt, long mutationVersion, ProjectionSettings settings) {
            this.startedAt = startedAt;
            this.mutationVersion = mutationVersion;
            this.settings = settings;
        }
    }

    private record GraceLookup(CurrentScan scan, UUID uuid, String username,
                               CompletableFuture<Integer> result) { }

    public record StreakStatus(
            int current,
            int highest,
            int availableGraces,
            int maxGraces,
            Duration timeUntilReset
    ) {
    }

    public record ClaimResult(
            int rewardStreak,
            int currentStreak,
            int highestStreak,
            boolean streakIncremented,
            boolean transferCooldown
    ) {
    }

    private record PreparedClaim(PlayerStreak streak, ClaimResult result) { }

    interface RewardDispatch {
        // False is reserved for recipient rejection before the first command. Dispatch errors must throw.
        CompletableFuture<Boolean> send(RewardDelivery delivery, int start, Supplier<CompletableFuture<Void>> journal);

        static IllegalStateException recipientMismatch() {
            return new IllegalStateException("Cannot verify reward recipient. Retry when the player is online.");
        }
    }

    record RewardRequest(String type, String resume, IntFunction<RewardDelivery> plan, RewardDispatch dispatch) { }

    record RewardDelivery(int tier, List<String> commands, String id) {
        RewardDelivery(int tier, List<String> commands) {
            this(tier, commands, UUID.randomUUID().toString().substring(24));
        }

        String key() { return id == null ? "legacy" : id; }

        String resumeAt(int index) {
            return tier + "/" + (index + 1) + "@" + key();
        }
    }

    private record PendingReward(String type, String username, RewardDelivery delivery,
                                 PreparedClaim claim, boolean delivered) { }

    private record Projection(
            int current,
            int highest,
            int graceUsed,
            long graceCycle,
            int availableGraces,
            boolean firstClaim,
            boolean expired,
            boolean pauseProtected,
            Duration timeUntilReset
    ) {
        private StreakStatus toStatus(int maxGraces) {
            return new StreakStatus(current, highest, availableGraces, maxGraces, timeUntilReset);
        }
    }

    public LoginStreakManager(JavaPlugin plugin) {
        this.plugin = plugin;
        this.graceOverrideResolver = createGraceOverrideResolver();
        this.bedrockIdentityResolver = createBedrockIdentityResolver();
        this.clock = Clock.systemUTC();
        this.refreshTimeoutMillis = 60_000L;
        refreshTimer.setRemoveOnCancelPolicy(true);
    }

    LoginStreakManager(Plugin plugin, Connection connection, Connection reader,
                       GraceOverrideResolver graceOverrideResolver, Clock clock, long refreshTimeoutMillis) {
        this.plugin = plugin;
        this.connection = connection;
        this.leaderboardReader = reader;
        this.graceOverrideResolver = graceOverrideResolver;
        this.bedrockIdentityResolver = null;
        this.clock = clock;
        this.refreshTimeoutMillis = refreshTimeoutMillis;
        refreshTimer.setRemoveOnCancelPolicy(true);
    }

    public boolean init() {
        getConfiguredGraceResetTime(); // Report an invalid anchor at startup, before the first claim.
        try {
            return runOnDbThread(() -> {
                try {
                    String url = "jdbc:sqlite:" + plugin.getDataFolder() + "/streaks.db";
                    connection = DriverManager.getConnection(url);
                    enableWal(connection);
                    initializeSchema(connection);
                    try (var query = connection.createStatement();
                         var rows = query.executeQuery("SELECT COUNT(*) FROM streak_pending_rewards")) {
                        if (rows.next() && rows.getInt(1) > 0)
                            plugin.getLogger().warning(rows.getInt(1) + " pending rewards. Inspect with /sham streak reward pending before resuming.");
                    }
                    leaderboardReader = DriverManager.getConnection(url);
                    configureReader(leaderboardReader);
                    return true;
                } catch (Exception ex) {
                    closeConnectionQuietly();
                    throw ex;
                }
            }).join();
        } catch (CompletionException ex) {
            plugin.getLogger().severe("Failed to initialize streak database: " + ex.getCause().getMessage());
            plugin.getLogger().throwing(getClass().getName(), "init", ex.getCause());
            return false;
        }
    }

    public void shutdown() {
        shutdownWithin(5000);
    }

    synchronized void shutdownWithin(long timeoutMillis) {
        if (closed) {
            return;
        }

        try {
            CompletableFuture<Void> cleanup;
            synchronized (dbExecutor) {
                closed = true;
                refreshTimer.shutdownNow();
                cleanup = CompletableFuture.runAsync(() -> {
                    if (currentScan != null) {
                        finishCurrentScan(currentScan, new IllegalStateException("Streak manager is already closed."));
                    }
                    for (LeaderboardCache board : new LeaderboardCache[]{currentLeaderboard, highestLeaderboard}) {
                        if (board.inFlight != null) {
                            completeLeaderboardRefresh(board, 0, 0, null,
                                    new IllegalStateException("Streak manager is already closed."));
                        }
                    }
                    closeConnectionQuietly();
                    for (var pending : List.copyOf(pendingClaims.values())) pending.cancel(false);
                    pendingClaims.clear();
                    nameTails.clear();
                    uuidTails.clear();
                    pendingNameLookups.clear();
                    cache.clear();
                    rewardPreviews.clear();
                    previewRefreshes.clear();
                    currentLeaderboard.rows = null;
                    highestLeaderboard.rows = null;
                }, dbExecutor);
            }
            cleanup.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            plugin.getLogger().warning("Streak database shutdown timed out. Queued writes and cleanup will continue in the background.");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            plugin.getLogger().warning("Failed to close streak database cleanly: " + cause.getMessage());
        } finally {
            // Preserve the queued close even if the server stops waiting.
            dbExecutor.shutdown();
        }
    }

    // An uncached name can match an earlier or later UUID command. Only wait for the
    // matching write once the lookup identifies the account.
    private record NameLookup(String alias, boolean writesStreak, CompletableFuture<Void> ready, CompletableFuture<UUID> identity,
                              CompletableFuture<Void> finished, Map<UUID, CompletableFuture<Void>> earlier) {
        CompletableFuture<Void> waitIfMatching(UUID uuid) {
            return identity.thenCompose(id -> uuid.equals(id) ? finished : CompletableFuture.completedFuture(null));
        }
    }

    CompletableFuture<Void> beforeCommandRead(String input, UUID uuid) {
        // A queued lookup must not capture an earlier cached command for the same name.
        String alias = input.toLowerCase(Locale.ROOT);
        for (var lookup : pendingNameLookups) {
            if (!lookup.ready().isDone() || !lookup.alias().equals(alias)) continue;
            lookup.identity().complete(uuid);
            return lookup.earlier().getOrDefault(uuid, CompletableFuture.completedFuture(null));
        }
        return CompletableFuture.completedFuture(null);
    }

    <T> CompletableFuture<T> inCommandOrder(String input, Supplier<CompletableFuture<T>> action) {
        return inCommandOrder(input, false, action);
    }

    <T> CompletableFuture<T> inWriteOrder(String input, Supplier<CompletableFuture<T>> action) {
        return inCommandOrder(input, true, action);
    }

    // Commands enter on the server thread. Order the entire lookup and write, even if the previous claim fails.
    private <T> CompletableFuture<T> inCommandOrder(String input, boolean writesStreak, Supplier<CompletableFuture<T>> action) {
        String name = input.trim();
        UUID requested = StreakTargetResolver.parseUuid(name);
        var cached = name.isEmpty() || requested != null ? null : plugin.getServer().getOfflinePlayerIfCached(name);
        String alias = name.toLowerCase(Locale.ROOT);
        UUID uuid = cached == null ? requested : cached.getUniqueId();
        var finished = new CompletableFuture<Void>();
        var waits = new ArrayList<CompletableFuture<Void>>();
        if (requested != null && !pendingNameLookups.isEmpty()) {
            // Paper returns the live Player when connected. An offline name can predate a
            // rename, so it cannot rule out a pending write to this UUID.
            var owner = pendingNameLookups.stream().anyMatch(lookup -> !lookup.identity().isDone())
                    ? plugin.getServer().getOfflinePlayer(requested) : null;
            String knownName = owner == null ? null : owner.getName();
            for (var lookup : pendingNameLookups) {
                if (lookup.identity().isDone() || knownName == null || knownName.isBlank()
                        || (lookup.writesStreak() && !(owner instanceof Player))
                        || lookup.alias().equalsIgnoreCase(knownName)) {
                    waits.add(lookup.waitIfMatching(requested));
                }
            }
        }
        if (requested == null) {
            var previous = nameTails.put(alias, finished);
            if (previous != null) waits.add(previous);
        }
        if (uuid != null) {
            var previous = uuidTails.put(uuid, finished);
            if (previous != null) waits.add(previous);
        }
        var ready = CompletableFuture.allOf(waits.toArray(CompletableFuture[]::new));
        // Never wait on a later UUID command, which may itself be waiting for this name.
        var lookup = uuid == null
                ? new NameLookup(alias, writesStreak, ready, new CompletableFuture<>(), finished, Map.copyOf(uuidTails)) : null;
        if (lookup != null) pendingNameLookups.add(lookup);
        var next = ready.isDone() ? ready.thenCompose(ignored -> action.get())
                : ready.thenComposeAsync(ignored -> action.get(), task -> plugin.getServer().getScheduler().runTask(plugin, task));
        return next.whenComplete((result, error) -> {
            if (lookup != null) {
                pendingNameLookups.remove(lookup);
                lookup.identity().complete(null);
            }
            if (requested == null) nameTails.remove(alias, finished);
            if (uuid != null) uuidTails.remove(uuid, finished);
            finished.complete(null);
        });
    }

    public CompletableFuture<StreakStatus> getStatusAsync(UUID uuid, String username) {
        return getStatusAsync(uuid, username, null);
    }

    public CompletableFuture<StreakStatus> getStatusAsync(UUID uuid, String username, Player player) {
        BedrockIdentityResolver.Identity bedrockIdentity = findPlayerIdentity(uuid, player);
        return resolveMaxGracePerCycleAsync(uuid, username, player)
                .thenCompose(maxGracePerCycle -> withIdentity(uuid, username,
                        bedrockIdentity == null ? null : bedrockIdentity.bedrockUuid(), () -> {
                    PlayerStreak streak = getOrLoad(uuid, username);
                    return project(streak, currentEpochSecond(), maxGracePerCycle).toStatus(streak.graceOr(maxGracePerCycle));
                }));
    }

    public CompletableFuture<StreakStatus> getExistingStatusAsync(PlayerStreak streak, Player player) {
        PlayerStreak snapshot = streak.copy();
        var allowance = snapshot.claimGrace == null
                ? resolveMaxGracePerCycleAsync(snapshot.uuid, snapshot.username, player)
                : CompletableFuture.completedFuture(snapshot.claimGrace);
        return allowance.thenApply(grace -> project(snapshot, currentEpochSecond(), grace).toStatus(grace));
    }

    public CompletableFuture<Integer> getCurrentStreakAsync(UUID uuid, String username) {
        return getCurrentStreakAsync(uuid, username, null);
    }

    public CompletableFuture<Integer> getCurrentStreakAsync(UUID uuid, String username, Player player) {
        return getStatusAsync(uuid, username, player).thenApply(StreakStatus::current);
    }

    private record RewardPreview(PlayerStreak streak, long cooldownUntil, int grace) { }

    public int getRewardPreviewStreak(Player player) {
        UUID uuid = player.getUniqueId();
        RewardPreview preview = rewardPreviews.get(uuid);
        var server = plugin.getServer();
        if (!server.isPrimaryThread()) {
            if (previewRefreshes.add(uuid)) server.getScheduler().runTask(plugin, () -> {
                previewRefreshes.remove(uuid);
                if (player.isOnline()) getRewardPreviewStreak(player);
            });
            return preview == null ? 0 : project(preview.streak(), currentEpochSecond(), preview.grace()).current();
        }
        int grace = getMaxGracePerCycle(player);
        if (preview != null) {
            if (preview.grace() != grace) rewardPreviews.computeIfPresent(uuid, (id, latest) ->
                    new RewardPreview(latest.streak(), latest.cooldownUntil(), grace));
            return project(preview.streak(), currentEpochSecond(), grace).current();
        }
        String name = player.getName();
        RewardPreview loading = new RewardPreview(new PlayerStreak(uuid, name, 0, 0, 0, 0, 0), 0, grace);
        if (rewardPreviews.putIfAbsent(uuid, loading) == null) {
            getStatusAsync(uuid, name, player).exceptionally(error -> {
                rewardPreviews.computeIfPresent(uuid, (id, latest) -> latest.streak() == loading.streak() ? null : latest);
                plugin.getLogger().warning("Failed to load reward preview for " + name + ": " + error.getMessage());
                return null;
            });
        }
        return 0;
    }

    boolean hasRewardPreviewCooldown(Player player) {
        if (!streakTransfersEnabled()) return false;
        RewardPreview preview = rewardPreviews.get(player.getUniqueId());
        return preview != null && preview.cooldownUntil() > currentEpochSecond();
    }

    public void forgetRewardPreview(UUID uuid) {
        rewardPreviews.remove(uuid);
    }

    public CompletableFuture<ClaimResult> processClaimAsync(UUID uuid, String username, boolean countsForStreak) {
        return processClaimAsync(uuid, username, countsForStreak, null);
    }

    public CompletableFuture<ClaimResult> processClaimAsync(UUID uuid, String username, boolean countsForStreak, Player player) {
        BedrockIdentityResolver.Identity bedrockIdentity = findPlayerIdentity(uuid, player);
        return processClaimAsync(uuid, username, countsForStreak, player,
                bedrockIdentity == null ? null : bedrockIdentity.bedrockUuid());
    }

    CompletableFuture<ClaimResult> processClaimAsync(UUID uuid, String username, boolean countsForStreak,
                                                     Player player, UUID bedrockUuid) {
        return processClaimAsync(uuid, username, countsForStreak, player, bedrockUuid,
                streak -> CompletableFuture.completedFuture(true));
    }

    CompletableFuture<ClaimResult> processClaimAsync(UUID uuid, String username, boolean countsForStreak,
                                                     Player player, UUID bedrockUuid,
                                                     IntFunction<CompletableFuture<Boolean>> deliver) {
        return resolveClaimGrace(uuid, username, player)
                .thenCompose(grace -> withIdentity(uuid, username, bedrockUuid,
                        () -> processClaim(uuid, username, countsForStreak, grace, deliver)))
                .thenCompose(claim -> claim);
    }

    CompletableFuture<ClaimResult> processRewardAsync(StreakTargetResolver.Target target, boolean countsForStreak,
                                                       RewardRequest request) {
        UUID uuid = target.uuid();
        String username = target.name();
        UUID bedrockUuid = target.bedrockUuid();
        // Explicit recovery uses the grace decision already stored in the journal.
        var graceFuture = request.resume() == null ? resolveClaimGrace(uuid, username, target.player())
                : CompletableFuture.completedFuture(0);
        return graceFuture
                .thenCompose(grace -> withIdentity(uuid, username, bedrockUuid,
                        () -> processReward(uuid, username, countsForStreak, grace, request)))
                .thenCompose(claim -> claim);
    }

    CompletableFuture<String> findPendingRewardNameAsync(UUID uuid, String type, String resume) {
        return runOnDbThread(() -> {
            PendingReward pending = readPendingReward(uuid, type, resume);
            return pending == null ? null : pending.username();
        });
    }

    public CompletableFuture<List<PlayerStreak>> getTopCurrentAsync(int limit) {
        return getLeaderboardAsync(limit, true);
    }

    public CompletableFuture<List<PlayerStreak>> getTopHighestAsync(int limit) {
        return getLeaderboardAsync(limit, false);
    }

    private CompletableFuture<List<PlayerStreak>> getLeaderboardAsync(int limit, boolean current) {
        if (limit <= 0) {
            return CompletableFuture.completedFuture(List.of());
        }
        return runOnDbThread(() -> {
            LeaderboardCache board = current ? currentLeaderboard : highestLeaderboard;
            if (board.inFlight != null) {
                if (board.inFlightVersion != leaderboardMutationVersion) {
                    // Let the original callers finish their snapshot before opening another cursor.
                    return board.inFlight.handle((rows, error) -> getLeaderboardAsync(LEADERBOARD_CACHE_SIZE, current))
                            .thenCompose(next -> next);
                }
                return board.inFlight;
            }
            long intervalMillis = TimeUnit.MINUTES.toMillis(Math.max(0L, getLeaderboardUpdateIntervalMinutes()));
            long now = clock.millis();
            if (board.rows != null && board.publishedVersion == leaderboardMutationVersion
                    && intervalMillis > 0 && now >= board.updatedAt && now - board.updatedAt < intervalMillis) {
                return CompletableFuture.completedFuture(board.rows);
            }
            if (now < board.retryAt) {
                return board.rows != null && board.publishedVersion == leaderboardMutationVersion
                        ? CompletableFuture.completedFuture(board.rows)
                        : CompletableFuture.<List<PlayerStreak>>failedFuture(board.failure);
            }
            board.inFlight = new CompletableFuture<>();
            CompletableFuture<List<PlayerStreak>> result = board.inFlight;
            long version = leaderboardMutationVersion;
            board.inFlightVersion = version;
            // Queue the scan so requests already queued can share it, including interval=0.
            runOnDbThread(() -> {
                try {
                    if (current) {
                        startCurrentScan(now, version);
                    } else {
                        completeLeaderboardRefresh(board, now, version, loadTopHighest(), null);
                    }
                } catch (Exception ex) {
                    completeLeaderboardRefresh(board, now, version, null, ex);
                }
                return null;
            });
            return result;
        }).thenCompose(refresh -> refresh).thenApply(rows -> copyLeaderboard(rows, limit));
    }

    private void completeLeaderboardRefresh(LeaderboardCache board, long startedAt, long version,
                                            List<PlayerStreak> rows, Throwable error) {
        CompletableFuture<List<PlayerStreak>> result = board.inFlight;
        board.inFlight = null;
        if (error == null) {
            board.rows = rows;
            board.updatedAt = startedAt;
            board.publishedVersion = version;
            board.failure = null;
            board.retryAt = 0;
            result.complete(rows);
        } else {
            Throwable cause = error instanceof CompletionException && error.getCause() != null
                    ? error.getCause() : error;
            board.failure = cause;
            board.retryAt = version == leaderboardMutationVersion ? clock.millis() + 5_000L : 0;
            if (!closed) {
                plugin.getLogger().warning("Failed to refresh streak leaderboard: " + cause.getMessage());
            }
            if (board.rows != null && board.publishedVersion == version && !closed) {
                result.complete(board.rows);
            } else {
                result.completeExceptionally(cause);
            }
        }
    }

    // Time out stalled work, not large leaderboards that are still advancing.
    private void watchProgress(CurrentScan scan) {
        long remaining = TimeUnit.MILLISECONDS.toNanos(refreshTimeoutMillis) - (System.nanoTime() - scan.lastProgress);
        if (remaining <= 0) {
            finishCurrentScan(scan, new TimeoutException("Current streak refresh stalled."));
            return;
        }
        scan.timeout = refreshTimer.schedule(() -> runOnDbThread(() -> {
            if (!scan.finished) watchProgress(scan);
            return null;
        }), remaining, TimeUnit.NANOSECONDS);
    }

    private void startCurrentScan(long startedAt, long version) {
        CurrentScan scan = new CurrentScan(startedAt, version, projectionSettings(currentEpochSecond()));
        currentScan = scan;
        try {
            watchProgress(scan);
            captureOnlineGracesAsync(scan.settings.defaultGrace()).whenComplete((onlineGraces, error) ->
                    runOnDbThread(() -> {
                        if (scan.finished) {
                            return null;
                        }
                        if (error != null) {
                            finishCurrentScan(scan, error);
                        } else {
                            scan.onlineGraces = onlineGraces;
                            openCurrentScan(scan);
                        }
                        return null;
                    }));
        } catch (Exception ex) {
            finishCurrentScan(scan, ex);
        }
    }

    private CompletableFuture<Map<UUID, Integer>> captureOnlineGracesAsync(int defaultGrace) {
        // Player permissions belong to the server thread; only immutable values reach the DB worker.
        return CompletableFuture.supplyAsync(() -> {
            Map<UUID, Integer> onlineGraces = new LinkedHashMap<>();
            for (Player player : plugin.getServer().getOnlinePlayers()) {
                onlineGraces.put(player.getUniqueId(), NumericPermission.highest(player, GRACE_PERMISSION_PREFIX, defaultGrace));
            }
            return Map.copyOf(onlineGraces);
        }, task -> plugin.getServer().getScheduler().runTask(plugin, task));
    }

    private void openCurrentScan(CurrentScan scan) {
        try {
            if (leaderboardReader == null) {
                throw new IllegalStateException("Leaderboard reader is not initialized.");
            }
            leaderboardReader.setAutoCommit(false);
            scan.statement = leaderboardReader.prepareStatement("""
                    SELECT * FROM streaks WHERE current_streak > 0
                    AND (? = 0 OR NOT EXISTS (
                        SELECT 1 FROM streak_identity_links WHERE bedrock_uuid = streaks.uuid
                    ))
                    ORDER BY current_streak DESC, username COLLATE NOCASE ASC
                    """);
            scan.statement.setBoolean(1, streakTransfersEnabled());
            scan.rows = scan.statement.executeQuery();
            processCurrentPage(scan);
        } catch (Exception ex) {
            finishCurrentScan(scan, ex);
        }
    }

    private void processCurrentPage(CurrentScan scan) {
        if (scan.finished) {
            return;
        }
        try {
            scan.lastProgress = System.nanoTime();
            List<PlayerStreak> page = new ArrayList<>(CURRENT_LEADERBOARD_PAGE_SIZE);
            for (int i = 0; i < CURRENT_LEADERBOARD_PAGE_SIZE; i++) {
                if (!scan.rows.next()) {
                    scan.exhausted = true;
                    break;
                }
                PlayerStreak row = readPlayerStreak(scan.rows, scan.settings);
                if (scan.top.size() == LEADERBOARD_CACHE_SIZE && row.current < scan.top.peek().current) {
                    scan.exhausted = true;
                    break;
                }
                page.add(row);
            }
            List<Integer> needsGrace = new ArrayList<>();
            for (int i = 0; i < page.size(); i++) {
                PlayerStreak row = page.get(i);
                long elapsed = Math.max(0L, scan.settings.now() - row.lastClaim);
                if (row.claimGrace == null && !scan.onlineGraces.containsKey(row.uuid) && graceOverrideResolver != null && row.lastClaim > 0
                        && elapsed / scan.settings.claimPeriodSeconds() >= 2) {
                    needsGrace.add(i);
                }
            }
            AsyncBatchResolver.resolveInBatches(needsGrace, GRACE_LOOKUP_CONCURRENCY,
                    index -> runOnDbThread(() -> queueGraceLookup(scan, page.get(index)))
                            .thenCompose(lookup -> lookup))
                    .whenComplete((overrides, error) -> runOnDbThread(() -> {
                        if (scan.finished) {
                            return null;
                        }
                        if (error != null) {
                            finishCurrentScan(scan, error);
                            return null;
                        }
                        try {
                            applyCurrentPage(scan, page, needsGrace, overrides);
                        } catch (Exception ex) {
                            finishCurrentScan(scan, ex);
                        }
                        return null;
                    }));
        } catch (Exception ex) {
            finishCurrentScan(scan, ex);
        }
    }

    private CompletableFuture<Integer> queueGraceLookup(CurrentScan scan, PlayerStreak row) {
        if (scan.finished) {
            return CompletableFuture.failedFuture(new IllegalStateException("Leaderboard scan has finished."));
        }
        // Fall back for display when every provider slot has already exceeded its deadline.
        int fallback = scan.settings.defaultGrace();
        if (activeGraceLookups.size() == GRACE_LOOKUP_CONCURRENCY && activeGraceLookups.values().stream()
                .allMatch(start -> System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(LOOKUP_TIMEOUT_SECONDS))) {
            return CompletableFuture.completedFuture(fallback);
        }
        CompletableFuture<Integer> result = new CompletableFuture<>();
        scan.lookups.add(result);
        queuedGraceLookups.addLast(new GraceLookup(scan, row.uuid, row.username, result));
        drainGraceLookups();
        return result.completeOnTimeout(fallback, LOOKUP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private void applyCurrentPage(CurrentScan scan, List<PlayerStreak> page,
                                  List<Integer> needsGrace, List<Integer> overrides) {
        int graceIndex = 0;
        for (int i = 0; i < page.size(); i++) {
            PlayerStreak row = page.get(i);
            if (scan.top.size() == LEADERBOARD_CACHE_SIZE && row.current < scan.top.peek().current) {
                scan.exhausted = true;
                break;
            }
            int grace = graceIndex < needsGrace.size() && needsGrace.get(graceIndex) == i
                    ? overrides.get(graceIndex++) : scan.onlineGraces.getOrDefault(row.uuid, scan.settings.defaultGrace());
            Projection projected = project(row, grace, scan.settings);
            if (projected.current() > 0) {
                row.current = projected.current();
                row.graceUsed = projected.graceUsed();
                row.graceWeek = projected.graceCycle();
                offerTopCandidate(scan.top, row, CURRENT_LEADERBOARD_ORDER);
            }
        }
        scan.lookups.clear();
        if (scan.exhausted) {
            finishCurrentScan(scan, null);
        } else {
            runOnDbThread(() -> {
                processCurrentPage(scan);
                return null;
            });
        }
    }

    private void drainGraceLookups() {
        while (activeGraceLookups.size() < GRACE_LOOKUP_CONCURRENCY && !queuedGraceLookups.isEmpty()) {
            GraceLookup lookup = queuedGraceLookups.removeFirst();
            if (lookup.result().isDone()) continue;
            activeGraceLookups.put(lookup, System.nanoTime());
            // Only the real provider completion releases a slot, even after a scan timeout.
            int fallback = lookup.scan().settings.defaultGrace();
            offlineGrace(lookup.uuid(), lookup.username(), fallback).whenComplete((grace, error) -> runOnDbThread(() -> {
                activeGraceLookups.remove(lookup);
                if (!lookup.scan().finished) {
                    lookup.scan().lastProgress = System.nanoTime();
                    lookup.result().complete(error == null ? grace : fallback);
                }
                drainGraceLookups();
                return null;
            }));
        }
    }

    private void finishCurrentScan(CurrentScan scan, Throwable error) {
        if (scan.finished) {
            return;
        }
        scan.finished = true;
        if (scan.timeout != null) {
            scan.timeout.cancel(false);
        }
        queuedGraceLookups.removeIf(lookup -> lookup.scan() == scan);
        for (CompletableFuture<Integer> lookup : scan.lookups) {
            if (!lookup.isDone()) {
                lookup.completeExceptionally(new IllegalStateException("Leaderboard scan has finished."));
            }
        }
        scan.lookups.clear();
        // Release every resource even if an earlier close fails.
        for (AutoCloseable resource : new AutoCloseable[]{scan.rows, scan.statement, () -> {
            if (leaderboardReader != null && !leaderboardReader.getAutoCommit()) {
                leaderboardReader.rollback();
            }
        }}) {
            if (resource != null) {
                try {
                    resource.close();
                } catch (Exception ex) {
                    if (error == null) {
                        error = ex;
                    } else {
                        error.addSuppressed(ex);
                    }
                }
            }
        }
        scan.rows = null;
        scan.statement = null;
        currentScan = null;
        completeLeaderboardRefresh(currentLeaderboard, scan.startedAt, scan.mutationVersion,
                error == null ? sortedTopCandidates(scan.top, CURRENT_LEADERBOARD_ORDER) : null, error);
        scan.top.clear();
    }

    static void enableWal(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("PRAGMA journal_mode=WAL")) {
            if (!result.next() || !"wal".equalsIgnoreCase(result.getString(1))) {
                throw new IllegalStateException("Streak database requires SQLite WAL mode for leaderboard snapshots.");
            }
        }
    }

    static void configureReader(Connection reader) throws Exception {
        try (Statement statement = reader.createStatement()) {
            statement.execute("PRAGMA query_only=ON");
        }
    }

    public CompletableFuture<PlayerStreak> findStreakByUuidAsync(UUID uuid) {
        return runOnDbThread(() -> {
            PlayerStreak streak = findByUuid(uuid);
            return streak == null ? null : streak.copy();
        });
    }

    public CompletableFuture<PlayerStreak> findStreakByUuidAsync(UUID uuid, String currentUsername) {
        return findStreakByUuidAsync(uuid, currentUsername, null);
    }

    CompletableFuture<PlayerStreak> findStreakByUuidAsync(UUID uuid, String currentUsername, UUID bedrockUuid) {
        return findStreakByUuidAsync(uuid, currentUsername, bedrockUuid, false);
    }

    CompletableFuture<PlayerStreak> findStreakByUuidAsync(UUID uuid, String currentUsername, UUID bedrockUuid,
                                                         boolean unconfirmedUnlink) {
        return withIdentity(uuid, currentUsername, bedrockUuid, () -> {
            if (unconfirmedUnlink && streakTransfersEnabled() && findLinkedJavaUuid(connection, uuid) != null) {
                throw new IllegalStateException("Floodgate could not confirm the saved link for " + uuid
                        + ". Keeping the link. Retry when the Bedrock player is online.");
            }
            PlayerStreak streak = findByUuid(uuid);
            if (streak != null && currentUsername != null && !currentUsername.isBlank()
                    && !Objects.equals(streak.username, currentUsername)) {
                streak.username = currentUsername;
                saveInternal(streak);
                invalidateLeaderboardCache();
            }
            return streak == null ? null : streak.copy();
        });
    }

    BedrockIdentityResolver bedrockIdentityResolver() {
        return bedrockIdentityResolver;
    }

    static void initializeSchema(Connection connection) throws Exception {
        try (Statement stmt = connection.createStatement()) {
            stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS streaks (
                uuid TEXT PRIMARY KEY,
                username TEXT,
                current_streak INTEGER,
                highest_streak INTEGER,
                last_claim BIGINT,
                grace_used INTEGER,
                grace_week INTEGER,
                claim_grace INTEGER
                )
            """);
            boolean migrate;
            try (var columns = stmt.executeQuery("SELECT 1 FROM pragma_table_info('streaks') WHERE name='claim_grace'")) {
                migrate = !columns.next();
            }
            if (migrate) stmt.executeUpdate("ALTER TABLE streaks ADD COLUMN claim_grace INTEGER");
            stmt.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_streaks_current_leaderboard
                ON streaks (current_streak DESC, username COLLATE NOCASE ASC)
            """);
            stmt.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_streaks_highest_leaderboard
                ON streaks (highest_streak DESC, username COLLATE NOCASE ASC)
            """);
            stmt.executeUpdate("DROP INDEX IF EXISTS idx_streaks_username_nocase");
            stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS streak_identity_links (
                    bedrock_uuid TEXT PRIMARY KEY,
                    java_uuid TEXT NOT NULL
                )
            """);
            stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS streak_transfer_cooldowns (
                    java_uuid TEXT PRIMARY KEY,
                    expires_at INTEGER NOT NULL
                )
                """);
            String journal = """
                    CREATE TABLE IF NOT EXISTS streak_pending_rewards (
                        uuid TEXT NOT NULL, payload TEXT NOT NULL, id TEXT NOT NULL,
                        PRIMARY KEY (uuid, id)
                    )
                    """;
            stmt.executeUpdate(journal);
            try (var columns = stmt.executeQuery("SELECT 1 FROM pragma_table_info('streak_pending_rewards') WHERE name='id'")) {
                migrate = !columns.next();
            }
            if (migrate) inTransaction(connection, () -> {
                stmt.executeUpdate("ALTER TABLE streak_pending_rewards RENAME TO streak_pending_legacy");
                stmt.executeUpdate(journal);
                stmt.executeUpdate("INSERT INTO streak_pending_rewards SELECT uuid, payload, 'legacy' FROM streak_pending_legacy");
                stmt.executeUpdate("DROP TABLE streak_pending_legacy");
                return null;
            });
        }
    }

    private BedrockIdentityResolver.Identity findPlayerIdentity(UUID uuid, Player player) {
        if (player == null || bedrockIdentityResolver == null || !streakTransfersEnabled()) {
            return null;
        }
        BedrockIdentityResolver.Identity identity = bedrockIdentityResolver.findOnlineIdentity(player.getUniqueId());
        return identity != null && identity.uuid().equals(uuid) ? identity : null;
    }

    private boolean streakTransfersEnabled() {
        return plugin.getConfig().getBoolean(STREAK_TRANSFERS_SETTING, false);
    }

    private StreakLinkingType streakLinkingType() {
        String configured = plugin.getConfig().getString(STREAK_LINKING_TYPE_SETTING, "highest");
        try {
            return StreakLinkingType.valueOf(configured.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            if (!warnedAboutStreakLinkingType) {
                warnedAboutStreakLinkingType = true;
                plugin.getLogger().warning("Invalid streak-linking-type. Use merge, highest, java, bedrock, or reset. Using highest.");
            }
            return StreakLinkingType.HIGHEST;
        }
    }

    private <T> CompletableFuture<T> withIdentity(UUID uuid, String username, UUID bedrock, Callable<T> action) {
        return withIdentity(uuid, username, bedrock, action, Map.of());
    }

    private <T> CompletableFuture<T> withIdentity(UUID uuid, String username, UUID bedrock, Callable<T> action,
                                                   Map<UUID, Integer> graces) {
        return runOnDbThread(() -> {
            var pending = pendingClaims.get(uuid);
            if ((pending == null || pending.isDone()) && bedrock != null) pending = pendingClaims.get(bedrock);
            if (pending != null && !pending.isDone()) {
                return pending.handle((result, error) -> null).thenCompose(ignored ->
                        withIdentity(uuid, username, bedrock, action, graces));
            }
            if (bedrock == null || !streakTransfersEnabled()) {
                return CompletableFuture.completedFuture(action.call());
            }
            if (!uuid.equals(bedrock)) {
                if (uuid.equals(findLinkedJavaUuid(connection, bedrock)))
                    return CompletableFuture.completedFuture(action.call());
                // A new link can replace Java progress. Finish recorded deliveries before choosing a source.
                settleDelivered(uuid);
                settleDelivered(bedrock);
                if (hasPendingReward(uuid) || hasPendingReward(bedrock))
                    throw new IllegalStateException("Transfer paused. Check /sham streak reward pending and resume by original UUID.");
            }
            if (graces.isEmpty() && !uuid.equals(bedrock) && streakLinkingType() == StreakLinkingType.HIGHEST) {
                // Resolve permissions only for a new transfer, outside the SQLite transaction.
                return captureOnlineGracesAsync(getMaxGracePerCycle()).thenCompose(online ->
                        linkGrace(online, uuid).thenCombine(linkGrace(online, bedrock),
                                (a, b) -> Map.of(uuid, a, bedrock, b)))
                        .thenCompose(resolved -> withIdentity(uuid, username, bedrock, action, resolved));
            }
            reconcileIdentity(uuid, username, bedrock, graces);
            return CompletableFuture.completedFuture(action.call());
        }).thenCompose(future -> future);
    }

    private CompletableFuture<Integer> linkGrace(Map<UUID, Integer> online, UUID uuid) {
        if (online.containsKey(uuid) || graceOverrideResolver == null)
            return CompletableFuture.completedFuture(online.getOrDefault(uuid, getMaxGracePerCycle()));
        // A temporary permission lookup failure must not decide which profile to keep.
        return lookupOfflineGrace(uuid, uuid.toString(), getMaxGracePerCycle());
    }

    private void reconcileIdentity(UUID effectiveUuid, String currentUsername, UUID bedrockUuid,
                                   Map<UUID, Integer> graces) throws Exception {
        long now = currentEpochSecond();
        boolean changed = effectiveUuid.equals(bedrockUuid)
                ? reconcileUnlinkedIdentity(connection, bedrockUuid)
                : reconcileLinkedIdentity(connection, bedrockUuid, effectiveUuid, currentUsername, streakLinkingType(),
                        streak -> activeStreakForLink(streak, now, graces, effectiveUuid), now, getClaimPeriodSeconds());
        if (changed) {
            cache.remove(bedrockUuid);
            cache.remove(effectiveUuid);
            invalidateLeaderboardCache();
            if (!bedrockUuid.equals(effectiveUuid)) rewardPreviews.remove(bedrockUuid);
            if (rewardPreviews.containsKey(effectiveUuid)) {
                long cooldownUntil = transferCooldownUntil(effectiveUuid);
                PlayerStreak saved = findByUuid(effectiveUuid);
                rewardPreviews.computeIfPresent(effectiveUuid, (uuid, previous) -> new RewardPreview(
                        saved == null ? new PlayerStreak(uuid, currentUsername, 0, 0, 0, 0, 0) : saved.copy(), cooldownUntil, previous.grace()));
            }
        }
    }

    private int activeStreakForLink(PlayerStreak saved, long now, Map<UUID, Integer> graces, UUID destination) {
        ProjectionSettings settings = projectionSettings(now);
        PlayerStreak streak = saved.copy();
        streak.graceWeek = loadedGraceCycle(streak.graceWeek, streak.lastClaim, settings);
        // A transferred streak must survive both its original and its destination's grace rules.
        int allowance = saved.graceOr(graces.get(saved.uuid));
        if (!saved.uuid.equals(destination)) allowance = Math.min(allowance, graces.get(destination));
        streak.claimGrace = null; // Use the capped allowance for this comparison only.
        return project(streak, allowance, settings).current();
    }

    static boolean reconcileLinkedIdentity(Connection connection, UUID bedrockUuid, UUID javaUuid,
                                            String javaUsername, StreakLinkingType type,
                                            ToIntFunction<PlayerStreak> activeStreak,
                                            long now, long claimPeriod) throws Exception {
        if (bedrockUuid.equals(javaUuid)) {
            throw new IllegalArgumentException("Linked Floodgate identities must have different UUIDs.");
        }

        return inTransaction(connection, () -> {
            if (javaUuid.equals(findLinkedJavaUuid(connection, bedrockUuid))) return false;

            if (type == StreakLinkingType.RESET) {
                deleteStreakRecord(connection, javaUuid);
                clearTransferCooldown(connection, javaUuid);
            } else {
                PlayerStreak bedrock = readStreakForReconciliation(connection, bedrockUuid);
                PlayerStreak java = readStreakForReconciliation(connection, javaUuid);
                PlayerStreak source = selectLinkSource(bedrock, java, type, activeStreak);
                if (source != null) {
                    PlayerStreak linked = linkedStreak(source, bedrock, java, javaUuid, javaUsername, type);
                    // A more generous destination must not revive an expired Bedrock streak.
                    if (type == StreakLinkingType.HIGHEST && source == bedrock && activeStreak.applyAsInt(source) == 0) {
                        linked.current = linked.graceUsed = 0;
                        linked.lastClaim = 0;
                    }
                    if (streaksDiffer(java, linked)) writeStreakRecord(connection, linked);
                    if (source == bedrock && source.lastClaim > 0 && now - source.lastClaim < claimPeriod) {
                        long expiresAt = source.lastClaim + Math.min(claimPeriod, Long.MAX_VALUE - source.lastClaim);
                        saveTransferCooldown(connection, javaUuid, expiresAt, now);
                    }
                }
            }
            // Keep the original Bedrock row for unlinking. The link hides it from the leaderboards.
            writeLinkedJavaUuid(connection, bedrockUuid, javaUuid);
            return true;
        });
    }

    static boolean reconcileUnlinkedIdentity(Connection connection, UUID bedrockUuid) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM streak_identity_links WHERE bedrock_uuid = ?")) {
            statement.setString(1, bedrockUuid.toString());
            return statement.executeUpdate() != 0;
        }
    }

    private static PlayerStreak selectLinkSource(PlayerStreak bedrock, PlayerStreak java, StreakLinkingType type,
                                                 ToIntFunction<PlayerStreak> activeStreak) {
        return java == null ? bedrock : bedrock == null ? java : switch (type) {
            case JAVA -> java;
            case BEDROCK -> bedrock;
            case MERGE -> java.lastClaim >= bedrock.lastClaim ? java : bedrock;
            case HIGHEST -> {
                int compared = Integer.compare(activeStreak.applyAsInt(java), activeStreak.applyAsInt(bedrock));
                yield compared > 0 || (compared == 0 && java.lastClaim >= bedrock.lastClaim) ? java : bedrock;
            }
            case RESET -> throw new IllegalArgumentException("Reset has no source streak.");
        };
    }

    private static PlayerStreak linkedStreak(PlayerStreak currentSource, PlayerStreak bedrock, PlayerStreak java,
                                              UUID javaUuid, String javaUsername, StreakLinkingType type) {
        String username = javaUsername != null && !javaUsername.isBlank()
                ? javaUsername
                : java != null ? java.username : bedrock.username;
        int highest = type == StreakLinkingType.MERGE || type == StreakLinkingType.HIGHEST
                ? Math.max(java != null ? java.highest : 0, bedrock != null ? bedrock.highest : 0)
                : currentSource.highest;
        PlayerStreak linked = new PlayerStreak(javaUuid, username, currentSource.current,
                highest, currentSource.lastClaim,
                currentSource.graceUsed, currentSource.graceWeek);
        linked.claimGrace = currentSource.claimGrace;
        return linked;
    }

    private static void saveTransferCooldown(Connection connection, UUID uuid, long expiresAt, long now) throws Exception {
        try (PreparedStatement cleanup = connection.prepareStatement(
                "DELETE FROM streak_transfer_cooldowns WHERE expires_at <= ?");
             PreparedStatement save = connection.prepareStatement("""
                INSERT INTO streak_transfer_cooldowns (java_uuid, expires_at) VALUES (?, ?)
                ON CONFLICT(java_uuid) DO UPDATE SET expires_at = MAX(expires_at, excluded.expires_at)
                """)) {
            cleanup.setLong(1, now);
            cleanup.executeUpdate();
            save.setString(1, uuid.toString());
            save.setLong(2, expiresAt);
            save.executeUpdate();
        }
    }

    private static void clearTransferCooldown(Connection connection, UUID uuid) throws SQLException {
        try (var delete = connection.prepareStatement("DELETE FROM streak_transfer_cooldowns WHERE java_uuid = ?")) {
            delete.setString(1, uuid.toString());
            delete.executeUpdate();
        }
    }

    private long transferCooldownUntil(UUID uuid) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT expires_at FROM streak_transfer_cooldowns WHERE java_uuid = ?")) {
            statement.setString(1, uuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getLong(1) : 0;
            }
        }
    }

    private static boolean streaksDiffer(PlayerStreak left, PlayerStreak right) {
        return left == null || right == null
                || !Objects.equals(left.uuid, right.uuid)
                || !Objects.equals(left.username, right.username)
                || left.current != right.current
                || left.highest != right.highest
                || normalizeEpochSeconds(left.lastClaim) != normalizeEpochSeconds(right.lastClaim)
                || left.graceUsed != right.graceUsed
                || left.graceWeek != right.graceWeek
                || !Objects.equals(left.claimGrace, right.claimGrace);
    }

    private static PlayerStreak readStreakForReconciliation(Connection connection, UUID uuid) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("SELECT * FROM streaks WHERE uuid = ?")) {
            statement.setString(1, uuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? readStoredStreak(result) : null;
            }
        }
    }

    private static void writeStreakRecord(Connection connection, PlayerStreak streak) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO streaks
                (uuid, username, current_streak, highest_streak, last_claim, grace_used, grace_week, claim_grace)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(uuid) DO UPDATE SET
                    username = excluded.username,
                    current_streak = excluded.current_streak,
                    highest_streak = excluded.highest_streak,
                    last_claim = excluded.last_claim,
                    grace_used = excluded.grace_used,
                    grace_week = excluded.grace_week,
                    claim_grace = excluded.claim_grace
                """)) {
            statement.setString(1, streak.uuid.toString());
            statement.setString(2, streak.username);
            statement.setInt(3, streak.current);
            statement.setInt(4, streak.highest);
            statement.setLong(5, normalizeEpochSeconds(streak.lastClaim));
            statement.setInt(6, streak.graceUsed);
            statement.setLong(7, streak.graceWeek);
            statement.setObject(8, streak.claimGrace);
            statement.executeUpdate();
        }
    }

    private static UUID findLinkedJavaUuid(Connection connection, UUID bedrockUuid) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT java_uuid FROM streak_identity_links WHERE bedrock_uuid = ?")) {
            statement.setString(1, bedrockUuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? UUID.fromString(result.getString(1)) : null;
            }
        }
    }

    private static void deleteStreakRecord(Connection connection, UUID uuid) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM streaks WHERE uuid = ?")) {
            statement.setString(1, uuid.toString());
            statement.executeUpdate();
        }
    }

    private static void writeLinkedJavaUuid(Connection connection, UUID bedrockUuid, UUID javaUuid) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO streak_identity_links (bedrock_uuid, java_uuid) VALUES (?, ?)
                ON CONFLICT(bedrock_uuid) DO UPDATE SET java_uuid = excluded.java_uuid
                """)) {
            statement.setString(1, bedrockUuid.toString());
            statement.setString(2, javaUuid.toString());
            statement.executeUpdate();
        }
    }

    private static <T> T inTransaction(Connection connection, SqlOperation<T> operation) throws Exception {
        if (!connection.getAutoCommit()) {
            throw new IllegalStateException("Streak transactions require an idle database connection.");
        }
        connection.setAutoCommit(false);
        try {
            T result = operation.execute();
            connection.commit();
            return result;
        } catch (Exception exception) {
            try {
                connection.rollback();
            } catch (Exception rollbackException) {
                exception.addSuppressed(rollbackException);
            }
            throw exception;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    @FunctionalInterface
    private interface SqlOperation<T> {
        T execute() throws Exception;
    }

    public CompletableFuture<PlayerStreak> setStreakAsync(UUID uuid, String username, int value, boolean modifyLastClaim) {
        return setStreakAsync(uuid, username, value, modifyLastClaim, null);
    }

    CompletableFuture<PlayerStreak> setStreakAsync(UUID uuid, String username, int value,
                                                   boolean modifyLastClaim, UUID bedrockUuid) {
        return withIdentity(uuid, username, bedrockUuid, () -> {
            settleDelivered(uuid);
            PlayerStreak streak = getOrLoad(uuid, username).copy();
            long now = currentEpochSecond();
            long currentGraceCycle = getCurrentGraceCycleKey(now);

            if (value > 0 && !modifyLastClaim && streak.lastClaim <= 0) {
                throw new IllegalArgumentException("No previous claim to preserve. Use modify-last-claim=true.");
            }
            streak.username = username;
            streak.current = Math.max(0, value);
            streak.highest = Math.max(streak.highest, streak.current);
            if (modifyLastClaim) streak.lastClaim = value > 0 ? now : 0;
            streak.graceUsed = 0;
            streak.graceWeek = currentGraceCycle;

            if (modifyLastClaim || value == 0) streak.claimGrace = null;
            saveProgress(streak, value == 0);
            invalidateLeaderboardCache();
            return streak.copy();
        });
    }

    public int getMaxGracePerCycle() {
        String axPath = "axrewards.login-streaks.default_grace_per_cycle";
        String oldAxPath = "axrewards.login-streaks.grace_per_cycle";
        String oldAxWeekPath = "axrewards.login-streaks.grace_per_week";
        String legacyPath = "login_streaks.default_grace_per_cycle";
        String oldLegacyPath = "login_streaks.grace_per_cycle";
        String oldLegacyWeekPath = "login_streaks.grace_per_week";

        String path = firstExplicitPath(axPath, oldAxPath, oldAxWeekPath, legacyPath, oldLegacyPath, oldLegacyWeekPath);
        return Math.max(0, plugin.getConfig().contains(path) ? plugin.getConfig().getInt(path) : 2);
    }

    public int getMaxGracePerCycle(Player player) {
        int defaultGrace = getMaxGracePerCycle();
        if (player == null) {
            return defaultGrace;
        }

        return NumericPermission.highest(player, GRACE_PERMISSION_PREFIX, defaultGrace);
    }

    private GraceOverrideResolver createGraceOverrideResolver() {
        if (!plugin.getServer().getPluginManager().isPluginEnabled("LuckPerms")) {
            return null;
        }

        try {
            GraceOverrideResolver resolver = LuckPermsGraceOverrideResolver.tryCreate(plugin.getServer());
            if (resolver != null) {
                plugin.getLogger().info("✅ LuckPerms grace override support enabled.");
            }
            return resolver;
        } catch (Throwable throwable) {
            plugin.getLogger().warning("❌ Failed to hook LuckPerms grace override support: " + throwable.getMessage());
            return null;
        }
    }

    private BedrockIdentityResolver createBedrockIdentityResolver() {
        if (!plugin.getServer().getPluginManager().isPluginEnabled("floodgate")) {
            return null;
        }

        try {
            Class<?> resolverClass = Class.forName("dev.shoam.streaks.FloodgateIdentityResolver", true,
                    plugin.getClass().getClassLoader());
            Method createMethod = resolverClass.getDeclaredMethod("create");
            createMethod.setAccessible(true);
            BedrockIdentityResolver resolver = (BedrockIdentityResolver) createMethod.invoke(null);
            if (resolver != null) {
                plugin.getLogger().info("Floodgate identity support enabled.");
            }
            return resolver;
        } catch (Throwable throwable) {
            Throwable cause = throwable instanceof InvocationTargetException invocation
                    && invocation.getCause() != null ? invocation.getCause() : throwable;
            plugin.getLogger().warning("Failed to hook Floodgate identity support: " + cause.getMessage());
            return null;
        }
    }

    private CompletableFuture<Integer> resolveMaxGracePerCycleAsync(UUID uuid, String username, Player player) {
        if (player != null) {
            return CompletableFuture.completedFuture(getMaxGracePerCycle(player));
        }
        return resolveMaxGracePerCycleAsync(uuid, username, getMaxGracePerCycle());
    }

    private CompletableFuture<Integer> resolveClaimGrace(UUID uuid, String username, Player player) {
        if (player != null) return CompletableFuture.completedFuture(getMaxGracePerCycle(player));
        return lookupOfflineGrace(uuid, username, getMaxGracePerCycle());
    }

    private CompletableFuture<Integer> lookupOfflineGrace(UUID uuid, String username, int defaultGrace) {
        return bounded(offlineGrace(uuid, username, defaultGrace));
    }

    private CompletableFuture<Integer> offlineGrace(UUID uuid, String username, int defaultGrace) {
        if (graceOverrideResolver == null) {
            return CompletableFuture.completedFuture(defaultGrace);
        }

        try {
            return graceOverrideResolver.resolveGraceOverride(uuid, username)
                    .thenApply(value -> value != null && value >= 0 ? value : defaultGrace);
        } catch (RuntimeException ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }

    private CompletableFuture<Integer> resolveMaxGracePerCycleAsync(UUID uuid, String username, int defaultGrace) {
        // A provisional default is safe for display only.
        return lookupOfflineGrace(uuid, username, defaultGrace)
                .exceptionally(error -> {
                    plugin.getLogger().warning("Failed to resolve grace override for " + username + ": " + error.getMessage());
                    return defaultGrace;
                });
    }

    public Duration getTimeUntilGraceReset() {
        long now = currentEpochSecond();
        long cycleSeconds = getGraceCycleSeconds();
        long anchorSeconds = getGraceResetAnchorEpochSecond();
        long cycleIndex = Math.floorDiv(now - anchorSeconds, cycleSeconds);
        long nextReset = anchorSeconds + ((cycleIndex + 1L) * cycleSeconds);
        return Duration.ofSeconds(Math.max(0L, nextReset - now));
    }

    private CompletableFuture<ClaimResult> processClaim(UUID uuid, String username, boolean countsForStreak,
            int maxGracePerCycle, IntFunction<CompletableFuture<Boolean>> deliver) throws Exception {
        settleDelivered(uuid);
        PreparedClaim claim = prepareClaim(uuid, username, countsForStreak, maxGracePerCycle);
        if (claim.result().transferCooldown()) return CompletableFuture.completedFuture(claim.result());
        return completeClaimAfterDelivery(uuid, deliver.apply(claim.result().rewardStreak()), ok -> ok ? saveClaim(claim) : null);
    }

    private PreparedClaim prepareClaim(UUID uuid, String username, boolean countsForStreak, int maxGracePerCycle)
            throws Exception {
        PlayerStreak streak = getOrLoad(uuid, username).copy();
        long now = currentEpochSecond();
        Projection projection = project(streak, now, maxGracePerCycle);
        int rewardStreak = projection.current();
        if (countsForStreak && streakTransfersEnabled() && transferCooldownUntil(uuid) > now) {
            return new PreparedClaim(null, new ClaimResult(rewardStreak, rewardStreak, projection.highest(), false, true));
        }
        if (!countsForStreak) {
            return new PreparedClaim(null, new ClaimResult(rewardStreak, rewardStreak, projection.highest(), false, false));
        }

        boolean startingOver = projection.firstClaim() || projection.expired();
        boolean incremented = !projection.pauseProtected() && rewardStreak < Integer.MAX_VALUE;
        streak.username = username;
        streak.graceWeek = projection.graceCycle();
        streak.claimGrace = maxGracePerCycle;
        streak.current = startingOver ? 1 : rewardStreak + (incremented ? 1 : 0);
        streak.highest = Math.max(streak.highest, incremented ? streak.current : projection.highest());
        streak.lastClaim = now;
        streak.graceUsed = startingOver ? 0 : projection.graceUsed();
        return new PreparedClaim(streak, new ClaimResult(rewardStreak, streak.current, streak.highest, incremented, false));
    }

    private ClaimResult saveClaim(PreparedClaim claim) throws Exception {
        if (claim.streak() != null) saveProgress(claim.streak(), false);
        return claim.result();
    }

    private CompletableFuture<ClaimResult> processReward(UUID uuid, String username,
            boolean countsForStreak, int maxGrace, RewardRequest request) throws Exception {
        if (request.resume() == null) settleDelivered(uuid);
        PendingReward pending = request.resume() == null ? null : readPendingReward(uuid, request.type(), request.resume());
        if (request.resume() != null && pending == null) {
            throw new IllegalArgumentException("Cannot resume. No pending reward for " + uuid + ".");
        }
        int start = request.resume() == null ? 0 : rewardStart(request.resume(), pending.delivery());
        if (pending != null && pending.delivered()) {
            return CompletableFuture.completedFuture(finishReward(uuid, pending));
        }

        PreparedClaim claim = pending == null ? prepareClaim(uuid, username, countsForStreak, maxGrace) : pending.claim();
        if (claim.result().transferCooldown()) return CompletableFuture.completedFuture(claim.result());
        RewardDelivery delivery = pending == null ? request.plan().apply(claim.result().rewardStreak()) : pending.delivery();
        if (delivery == null) return CompletableFuture.completedFuture(saveClaim(claim));
        if (pending != null && start == delivery.commands().size()) {
            return CompletableFuture.completedFuture(finishReward(uuid, pending));
        }
        if (username.codePoints().anyMatch(Character::isWhitespace)
                && delivery.commands().subList(start, delivery.commands().size()).stream().anyMatch(cmd -> cmd.contains("%player%"))) {
            return CompletableFuture.completedFuture(null);
        }

        PendingReward queued = pending == null
                ? new PendingReward(request.type(), username, delivery, claim, false) : pending;
        var sent = request.dispatch().send(delivery, start, () -> pending != null
                ? CompletableFuture.completedFuture(null)
                : runOnDbThread(() -> { savePendingReward(uuid, queued); return null; }));
        return completeClaimAfterDelivery(uuid, sent, ok -> {
            if (ok) return finishReward(uuid, queued);
            if (pending == null) deletePendingReward(uuid, queued);
            throw RewardDispatch.recipientMismatch();
        });
    }

    private static int rewardStart(String resume, RewardDelivery delivery) {
        resume = resume.split("@", 2)[0];
        int start = Integer.parseInt(resume.substring(resume.indexOf('/') + 1)) - 1;
        if (delivery == null || start < 0 || !resume.equals(delivery.tier() + "/" + (start + 1))
                || start > delivery.commands().size()) {
            throw new IllegalArgumentException("Cannot resume. Check the reward tier and command number.");
        }
        return start;
    }

    private void settleDelivered(UUID uuid) throws Exception {
        PendingReward delivered;
        while ((delivered = readPendingReward(uuid, null, null)) != null) finishReward(uuid, delivered);
    }

    private boolean hasPendingReward(UUID uuid) throws SQLException {
        try (var query = connection.prepareStatement("SELECT 1 FROM streak_pending_rewards WHERE uuid = ?")) {
            query.setString(1, uuid.toString());
            try (var rows = query.executeQuery()) { return rows.next(); }
        }
    }

    CompletableFuture<List<String>> pendingRewardsAsync(int page) {
        return runOnDbThread(() -> {
            List<String> lines = new ArrayList<>();
            try (var query = connection.prepareStatement(
                    "SELECT uuid, payload FROM streak_pending_rewards ORDER BY rowid LIMIT 11 OFFSET ?")) {
                query.setLong(1, (page - 1L) * 10);
                try (var rows = query.executeQuery()) {
                    while (lines.size() < 10 && rows.next()) {
                        var reward = JSON.fromJson(rows.getString(2), PendingReward.class);
                        lines.add(rows.getString(1) + " " + reward.type() + " (" + reward.username() + ") "
                                + (reward.delivered() ? "delivery recorded" : "verify delivery")
                                + " | tier " + reward.delivery().tier() + ", " + reward.delivery().commands().size()
                                + " commands | --resume=" + reward.delivery().tier() + "/<number>@" + reward.delivery().key());
                    }
                    if (lines.size() == 10 && rows.next()) lines.add("Next page: /sham streak reward pending --page=" + (page + 1));
                }
            }
            return lines;
        });
    }

    // Ordinary calls finalize confirmed deliveries only. Never replay unverified commands automatically.
    private PendingReward readPendingReward(UUID uuid, String type, String resume) throws SQLException {
        String key = resume != null && resume.contains("@") ? resume.substring(resume.indexOf('@') + 1) : null;
        String filter = resume == null ? " AND json_extract(payload, '$.delivered') = 1" : key == null ? "" : " AND id = ?";
        try (var query = connection.prepareStatement("SELECT payload FROM streak_pending_rewards WHERE uuid = ?" + filter)) {
            query.setString(1, uuid.toString());
            if (key != null) query.setString(2, key);
            try (var rows = query.executeQuery()) {
                PendingReward match = null;
                while (rows.next()) {
                    var reward = JSON.fromJson(rows.getString(1), PendingReward.class);
                    if (resume == null) return reward;
                    if (!reward.type().equalsIgnoreCase(type)) continue;
                    if (match != null) throw new IllegalArgumentException(
                            "Multiple pending rewards. Use the @id shown by /sham streak reward pending.");
                    match = reward;
                }
                return match;
            }
        }
    }

    private void savePendingReward(UUID uuid, PendingReward pending) throws SQLException {
        String sql = pending.delivered()
                ? "UPDATE streak_pending_rewards SET payload = ? WHERE uuid = ? AND id = ?"
                : "INSERT INTO streak_pending_rewards (payload, uuid, id) VALUES (?, ?, ?)";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, JSON.toJson(pending));
            statement.setString(2, uuid.toString());
            statement.setString(3, pending.delivery().key());
            if (statement.executeUpdate() != 1) throw new SQLException("Missing reward journal entry.");
        }
    }

    private void deletePendingReward(UUID uuid, PendingReward pending) throws SQLException {
        try (var statement = connection.prepareStatement("DELETE FROM streak_pending_rewards WHERE uuid = ? AND id = ?")) {
            statement.setString(1, uuid.toString());
            statement.setString(2, pending.delivery().key());
            statement.executeUpdate();
        }
    }

    private void saveProgress(PlayerStreak streak, boolean reset) throws Exception {
        cache.remove(streak.uuid); // Repopulate only after the entire transaction commits.
        inTransaction(connection, () -> {
            if (reset) clearTransferCooldown(connection, streak.uuid);
            writeProgress(streak, null);
            return null;
        });
        cachePlayer(streak.uuid, streak);
        if (reset) rewardPreviews.computeIfPresent(streak.uuid, (id, old) -> new RewardPreview(streak.copy(), 0, old.grace()));
    }

    private void writeProgress(PlayerStreak streak, String journalId) throws Exception {
        writeStreakRecord(connection, streak);
        // Fresh writes supersede all snapshots. Recovery only supersedes earlier journal entries.
        try (var update = connection.prepareStatement("""
                UPDATE streak_pending_rewards SET payload = json_remove(payload, '$.claim.streak')
                WHERE uuid = ? AND json_type(payload, '$.claim.streak') = 'object'
                  AND (? IS NULL OR rowid < (SELECT rowid FROM streak_pending_rewards WHERE uuid = ? AND id = ?))
                """)) {
            update.setString(1, streak.uuid.toString());
            update.setString(2, journalId);
            update.setString(3, streak.uuid.toString());
            update.setString(4, journalId);
            update.executeUpdate();
        }
    }

    private ClaimResult finishReward(UUID uuid, PendingReward pending) {
        PreparedClaim claim = pending.claim();
        PlayerStreak streak = claim.streak();
        try {
            if (!pending.delivered()) {
                savePendingReward(uuid, new PendingReward(pending.type(), pending.username(), pending.delivery(), claim,
                        true));
            }
            // Commit the streak and clear the delivery record together.
            inTransaction(connection, () -> {
                if (streak != null) {
                    PlayerStreak saved = readStreakForReconciliation(connection, uuid);
                    if (saved != null && saved.username != null && !saved.username.isBlank()) {
                        streak.username = saved.username;
                    }
                    writeProgress(streak, pending.delivery().key());
                }
                deletePendingReward(uuid, pending);
                return null;
            });
        } catch (Exception ex) {
            var delivery = pending.delivery();
            throw new IllegalStateException("Could not save the reward claim. After verifying delivery, retry with --resume="
                    + delivery.resumeAt(delivery.commands().size()) + " to save without dispatching commands. "
                    + ex.getMessage(), ex);
        }
        if (streak != null) cachePlayer(uuid, streak);
        return claim.result();
    }

    @FunctionalInterface
    private interface ClaimCompletion {
        ClaimResult finish(boolean dispatched) throws Exception;
    }

    private CompletableFuture<ClaimResult> completeClaimAfterDelivery(UUID uuid, CompletableFuture<Boolean> delivery,
                                                                       ClaimCompletion completion) throws Exception {
        // Never block SQLite waiting for Bukkit. Serialize claims for the same UUID until delivery settles.
        if (delivery.isDone()) return CompletableFuture.completedFuture(completion.finish(delivery.join()));
        var pending = delivery.thenCompose(ok -> runOnDbThread(() -> completion.finish(ok)));
        pendingClaims.put(uuid, pending);
        pending.whenComplete((result, error) -> runOnDbThread(() -> pendingClaims.remove(uuid, pending)));
        return pending;
    }

    private PlayerStreak getOrLoad(UUID uuid, String username) throws Exception {
        PlayerStreak streak = findByUuid(uuid);
        if (streak == null) {
            streak = new PlayerStreak(uuid, username, 0, 0, 0, 0,
                    getCurrentGraceCycleKey(currentEpochSecond()));
            cachePlayer(uuid, null); // Cache the database miss separately from the status shown to players.
        } else if (!Objects.equals(streak.username, username)) {
            streak.username = username;
            saveInternal(streak);
            invalidateLeaderboardCache();
        }
        if (rewardPreviews.containsKey(uuid)) {
            long cooldown = transferCooldownUntil(uuid);
            var snapshot = streak.copy();
            rewardPreviews.computeIfPresent(uuid, (key, previous) -> new RewardPreview(snapshot, cooldown, previous.grace()));
        }
        return streak;
    }

    private PlayerStreak findByUuid(UUID uuid) throws Exception {
        if (cache.containsKey(uuid)) {
            return cache.get(uuid);
        }

        ensureConnection();

        try (PreparedStatement ps = connection.prepareStatement("SELECT * FROM streaks WHERE uuid=?")) {
            ps.setString(1, uuid.toString());

            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return loadFromResultSet(rs);
                }
            }
        }

        return null;
    }

    private PlayerStreak loadFromResultSet(ResultSet rs) throws Exception {
        long storedLastClaim = rs.getLong("last_claim");
        PlayerStreak loaded = readPlayerStreak(rs, projectionSettings(currentEpochSecond()));
        cachePlayer(loaded.uuid, loaded);
        if (loaded.lastClaim != storedLastClaim) {
            saveInternal(loaded);
        }
        return loaded;
    }

    private void saveInternal(PlayerStreak streak) throws Exception {
        streak.lastClaim = normalizeEpochSeconds(streak.lastClaim);
        try {
            ensureConnection();
            writeStreakRecord(connection, streak);
            cachePlayer(streak.uuid, streak);
        } catch (Exception ex) {
            // Callers may have mutated the cached object before attempting persistence.
            cache.remove(streak.uuid);
            throw ex;
        }
    }

    private void cachePlayer(UUID uuid, PlayerStreak streak) {
        if (streak != null) rewardPreviews.computeIfPresent(uuid, (key, previous) ->
                new RewardPreview(streak.copy(), previous.cooldownUntil(), previous.grace()));
        int configured = plugin.getConfig().getInt("axrewards.login-streaks.player_cache_max_entries",
                DEFAULT_PLAYER_CACHE_MAX_ENTRIES);
        int capacity = configured < 0 ? DEFAULT_PLAYER_CACHE_MAX_ENTRIES : configured;
        if (capacity == 0) {
            cache.clear();
            return;
        }
        cache.put(uuid, streak);
        while (cache.size() > capacity) {
            cache.remove(cache.keySet().iterator().next());
        }
    }

    private ProjectionSettings projectionSettings(long now) {
        long cycleSeconds = getGraceCycleSeconds(), anchorSeconds = getGraceResetAnchorEpochSecond();
        return new ProjectionSettings(now, Math.floorDiv(now - anchorSeconds, cycleSeconds),
                getClaimPeriodSeconds(), plugin.getConfig().getBoolean("axrewards.login-streaks.pause", false),
                getMaxGracePerCycle(), cycleSeconds, anchorSeconds);
    }

    private Projection project(PlayerStreak streak, long now, int maxGrace) {
        return project(streak, maxGrace, projectionSettings(now));
    }

    private Projection project(PlayerStreak streak, int maxGrace, ProjectionSettings settings) {
        maxGrace = streak.graceOr(maxGrace);
        long now = settings.now();
        long currentGraceCycle = settings.graceCycle();
        int effectiveGraceUsed = streak.graceWeek == currentGraceCycle ? streak.graceUsed : 0;

        if (streak.lastClaim <= 0) {
            return new Projection(
                    0,
                    streak.highest,
                    0,
                    currentGraceCycle,
                    maxGrace,
                    true,
                    false,
                    false,
                    null
            );
        }

        long lastClaim = normalizeEpochSeconds(streak.lastClaim);
        long claimPeriodSeconds = settings.claimPeriodSeconds();
        long missedWindows = missedWindows(lastClaim, now, claimPeriodSeconds);
        long cycleStart = settings.anchorSeconds() + currentGraceCycle * settings.cycleSeconds();
        long consumedGrace = missedWindows - missedWindows(lastClaim, cycleStart - 1, claimPeriodSeconds);
        int availableBefore = Math.max(0, maxGrace - effectiveGraceUsed);
        boolean pause = settings.pause();
        boolean expired = consumedGrace > availableBefore;
        if (missedWindows > 0) {
            long firstCycle = settings.cycleAt(lastClaim + 2L * claimPeriodSeconds);
            long firstEnd = settings.anchorSeconds() + (firstCycle + 1L) * settings.cycleSeconds();
            long firstMissed = Math.min(missedWindows, missedWindows(lastClaim, firstEnd - 1, claimPeriodSeconds));
            int firstUsed = streak.graceWeek == firstCycle ? streak.graceUsed : 0;
            expired |= firstMissed > Math.max(0, maxGrace - firstUsed);
            long fullCycles = currentGraceCycle - firstCycle - 1;
            long perCycle = settings.cycleSeconds() / claimPeriodSeconds;
            // Complete cycles contain floor(cycle/period) or ceil(cycle/period) deadlines.
            long middleMissed = missedWindows - consumedGrace - firstMissed;
            expired |= fullCycles > 0 && (perCycle > maxGrace
                    || perCycle == maxGrace && middleMissed > (long) maxGrace * fullCycles);
        }

        if (expired) {
            if (pause) {
                return new Projection(
                        streak.current,
                        streak.highest,
                        effectiveGraceUsed,
                        currentGraceCycle,
                        0,
                        false,
                        false,
                        true,
                        Duration.ZERO
                );
            }

            return new Projection(
                    0,
                    streak.highest,
                    maxGrace,
                    currentGraceCycle,
                    0,
                    false,
                    true,
                    false,
                    Duration.ZERO
            );
        }

        int availableAfter = availableBefore - (int) consumedGrace;
        Duration remaining = timeUntilExpiry(lastClaim, availableAfter, maxGrace, settings);

        return new Projection(
                streak.current,
                streak.highest,
                effectiveGraceUsed + (int) consumedGrace,
                currentGraceCycle,
                availableAfter,
                false,
                false,
                false,
                remaining
        );
    }

    private static long missedWindows(long lastClaim, long time, long period) {
        return Math.max(0L, Math.floorDiv(time - lastClaim, period) - 1L);
    }

    private static Duration timeUntilExpiry(long lastClaim, int available, int maxGrace, ProjectionSettings settings) {
        long period = settings.claimPeriodSeconds(), cycle = settings.cycleSeconds();
        long next = lastClaim + (missedWindows(lastClaim, settings.now(), period) + 2) * period;
        long deadlineCycle = settings.cycleAt(next);
        long reset = settings.anchorSeconds() + (deadlineCycle + 1L) * cycle;
        long expiry = next + (deadlineCycle == settings.graceCycle() ? available : (long) maxGrace) * period;
        if (expiry >= reset) {
            // A deadline exactly at reset spends the new cycle's allowance.
            if (maxGrace >= Math.ceilDiv(cycle, period)) return null; // No finite expiry.
            long first = lastClaim + (missedWindows(lastClaim, reset - 1, period) + 2) * period;
            if (maxGrace == cycle / period) {
                // Skip sparse cycles until one contains an extra missed deadline.
                reset += (first - reset) / (cycle % period) * cycle;
                first = lastClaim + (missedWindows(lastClaim, reset - 1, period) + 2) * period;
            }
            expiry = first + (long) maxGrace * period;
        }
        return Duration.ofSeconds(Math.max(0L, expiry - settings.now()));
    }

    private List<PlayerStreak> loadTopHighest() throws Exception {
        ensureConnection();
        ProjectionSettings settings = projectionSettings(currentEpochSecond());

        try (PreparedStatement ps = connection.prepareStatement("""
            SELECT * FROM streaks
            WHERE (? = 0 OR NOT EXISTS (
                SELECT 1 FROM streak_identity_links WHERE bedrock_uuid = streaks.uuid
            ))
            ORDER BY highest_streak DESC, username COLLATE NOCASE ASC
            LIMIT ?
        """)) {
            ps.setBoolean(1, streakTransfersEnabled());
            ps.setInt(2, LEADERBOARD_CACHE_SIZE);

            try (ResultSet rs = ps.executeQuery()) {
                PriorityQueue<PlayerStreak> top = new PriorityQueue<>(LEADERBOARD_CACHE_SIZE, HIGHEST_LEADERBOARD_ORDER.reversed());
                while (rs.next()) {
                    offerTopCandidate(top, readPlayerStreak(rs, settings), HIGHEST_LEADERBOARD_ORDER);
                }
                return sortedTopCandidates(top, HIGHEST_LEADERBOARD_ORDER);
            }
        }
    }

    private PlayerStreak readPlayerStreak(ResultSet rs, ProjectionSettings settings) throws Exception {
        PlayerStreak streak = readStoredStreak(rs);
        streak.graceWeek = loadedGraceCycle(streak.graceWeek, streak.lastClaim, settings);
        return streak;
    }

    private static PlayerStreak readStoredStreak(ResultSet rs) throws SQLException {
        PlayerStreak streak = new PlayerStreak(
                UUID.fromString(rs.getString("uuid")),
                rs.getString("username"),
                rs.getInt("current_streak"),
                rs.getInt("highest_streak"),
                normalizeEpochSeconds(rs.getLong("last_claim")),
                rs.getInt("grace_used"),
                rs.getLong("grace_week")
        );
        streak.claimGrace = (Integer) rs.getObject("claim_grace");
        return streak;
    }

    private static long loadedGraceCycle(long graceCycle, long lastClaim, ProjectionSettings settings) {
        return graceCycle <= 53 ? settings.cycleAt(lastClaim > 0 ? lastClaim : settings.now()) : graceCycle;
    }

    static void offerTopCandidate(PriorityQueue<PlayerStreak> top,
                                  PlayerStreak candidate,
                                  Comparator<PlayerStreak> order) {
        if (top.size() < LEADERBOARD_CACHE_SIZE) {
            top.offer(candidate);
            return;
        }

        if (order.compare(candidate, top.peek()) < 0) {
            top.poll();
            top.offer(candidate);
        }
    }

    static List<PlayerStreak> sortedTopCandidates(PriorityQueue<PlayerStreak> top,
                                                    Comparator<PlayerStreak> order) {
        return top.stream().sorted(order).toList();
    }

    private List<PlayerStreak> copyLeaderboard(List<PlayerStreak> source, int limit) {
        return source.stream()
                .limit(Math.max(0, limit))
                .map(PlayerStreak::copy)
                .toList();
    }

    private void invalidateLeaderboardCache() {
        leaderboardMutationVersion++;
        currentLeaderboard.retryAt = highestLeaderboard.retryAt = 0;
    }

    private long getCurrentGraceCycleKey(long nowEpochSecond) {
        long anchorSeconds = getGraceResetAnchorEpochSecond();
        long cycleSeconds = getGraceCycleSeconds();
        return Math.floorDiv(nowEpochSecond - anchorSeconds, cycleSeconds);
    }

    private long getGraceResetAnchorEpochSecond() {
        ZonedDateTime epoch = Instant.EPOCH.atZone(GRACE_ZONE);
        DayOfWeek resetDay = getConfiguredGraceResetDayOfWeek();
        LocalTime resetTime = getConfiguredGraceResetTime();

        return epoch
                .with(TemporalAdjusters.nextOrSame(resetDay))
                .with(resetTime)
                .withSecond(0)
                .toEpochSecond();
    }

    private long getClaimPeriodSeconds() {
        return Math.max(1L, getDurationConfig("claim_period", Duration.ofDays(1)).toSeconds());
    }

    private long getGraceCycleSeconds() {
        return Math.max(1L, getDurationConfig("grace_reset_period", Duration.ofDays(7)).toSeconds());
    }

    private Duration getDurationConfig(String key, Duration def) {
        String raw = getConfigStringWithFallback(key, null);
        if (raw == null || raw.isBlank()) {
            return def;
        }

        try {
            Duration parsed = parseDuration(raw.trim());
            // Keep deadline arithmetic and cycle indices within range even for second-long cycles.
            return parsed == null || parsed.toSeconds() < 1 || parsed.compareTo(Duration.ofDays(3650)) > 0 ? def : parsed;
        } catch (NumberFormatException | ArithmeticException invalid) {
            return def;
        }
    }

    private Duration parseDuration(String raw) {
        try {
            return Duration.parse(raw.toUpperCase(Locale.ROOT));
        } catch (Exception ignored) {
        }

        Matcher matcher = DURATION_TOKEN.matcher(raw);
        long totalSeconds = 0L;
        int end = 0;
        boolean matched = false;

        while (matcher.find()) {
            if (!raw.substring(end, matcher.start()).trim().isEmpty()) {
                return null;
            }

            long amount = Long.parseLong(matcher.group(1));
            char unit = Character.toLowerCase(matcher.group(2).charAt(0));

            long multiplier = switch (unit) {
                case 'm' -> 60;
                case 'h' -> 3_600;
                case 'd' -> 86_400;
                case 'w' -> 604_800;
                default -> 1; // seconds
            };
            totalSeconds = Math.addExact(totalSeconds, Math.multiplyExact(amount, multiplier));

            matched = true;
            end = matcher.end();
        }

        if (!matched || !raw.substring(end).trim().isEmpty()) {
            return null;
        }

        return Duration.ofSeconds(totalSeconds);
    }

    private DayOfWeek getConfiguredGraceResetDayOfWeek() {
        int rawDay = Math.clamp(getGraceResetDay(), 0, 6);

        return switch (rawDay) {
            case 1 -> DayOfWeek.MONDAY;
            case 2 -> DayOfWeek.TUESDAY;
            case 3 -> DayOfWeek.WEDNESDAY;
            case 4 -> DayOfWeek.THURSDAY;
            case 5 -> DayOfWeek.FRIDAY;
            case 6 -> DayOfWeek.SATURDAY;
            default -> DayOfWeek.SUNDAY;
        };
    }

    private LocalTime getConfiguredGraceResetTime() {
        String raw = getConfigStringWithFallback("grace_reset_time", "0:00");

        try {
            return LocalTime.parse(raw.trim(), GRACE_TIME_FORMAT);
        } catch (DateTimeParseException ex) {
            if (warnedAboutGraceResetTime.compareAndSet(false, true)) {
                plugin.getLogger().warning("Invalid grace_reset_time. Use a quoted UTC time such as \"18:30\". Using 00:00.");
            }
            return LocalTime.MIDNIGHT;
        }
    }

    private static long normalizeEpochSeconds(long value) {
        if (value >= MILLIS_THRESHOLD) {
            return value / 1000L;
        }
        return value;
    }

    private String firstExplicitPath(String... paths) {
        for (String path : paths) {
            if (plugin.getConfig().contains(path, true)) {
                return path;
            }
        }
        return paths[0];
    }

    private int getGraceResetDay() {
        String axPath = "axrewards.login-streaks.grace_reset_day";
        String oldPath = "login_streaks.grace_reset_day";
        return plugin.getConfig().getInt(firstExplicitPath(axPath, oldPath));
    }

    private long getLeaderboardUpdateIntervalMinutes() {
        String axPath = "axrewards.login-streaks.leaderboard_update_interval_minutes";
        String oldPath = "login_streaks.leaderboard_update_interval_minutes";
        String path = firstExplicitPath(axPath, oldPath);
        return plugin.getConfig().contains(path) ? plugin.getConfig().getLong(path) : 10L;
    }

    private String getConfigStringWithFallback(String key, String def) {
        String axPath = "axrewards.login-streaks." + key;
        String oldPath = "login_streaks." + key;
        String value = plugin.getConfig().getString(firstExplicitPath(axPath, oldPath));
        return value == null ? def : value;
    }

    private long currentEpochSecond() {
        return clock.instant().getEpochSecond();
    }

    private void ensureConnection() {
        if (connection == null) {
            throw new IllegalStateException("Streak database is not initialized.");
        }
    }

    private void closeConnectionQuietly() {
        for (Connection resource : new Connection[]{leaderboardReader, connection}) {
            if (resource != null) {
                try {
                    resource.close();
                } catch (Exception ex) {
                    plugin.getLogger().warning("Failed to close streak database: " + ex.getMessage());
                }
            }
        }
        leaderboardReader = null;
        connection = null;
    }

    private <T> CompletableFuture<T> runOnDbThread(Callable<T> callable) {
        // Keep accepted work ahead of shutdown's connection cleanup.
        synchronized (dbExecutor) {
            if (closed) {
                return CompletableFuture.failedFuture(new IllegalStateException("Streak manager is already closed."));
            }

            try {
                return CompletableFuture.supplyAsync(() -> {
                    try {
                        return callable.call();
                    } catch (Exception ex) {
                        throw new CompletionException(ex);
                    }
                }, dbExecutor);
            } catch (RejectedExecutionException ex) {
                return CompletableFuture.failedFuture(ex);
            }
        }
    }

}
