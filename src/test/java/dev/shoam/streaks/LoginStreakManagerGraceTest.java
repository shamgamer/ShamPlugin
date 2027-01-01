package dev.shoam.streaks;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class LoginStreakManagerGraceTest {
    @ParameterizedTest @ValueSource(ints = {0, 3})
    void allowanceIsFrozenUntilNextClaimEvenAfterReload(int grace) throws Exception {
        try (var db = database()) {
            db.config.set(BASE + "player_cache_max_entries", 0);
            db.config.set(BASE + "default_grace_per_cycle", grace);
            UUID id = UUID.randomUUID();
            db.manager.processClaimAsync(id, "Player", true).join();
            db.clock.advance(Duration.ofDays(2));
            db.config.set(BASE + "default_grace_per_cycle", 3 - grace);
            assertEquals(grace, status(db, id).maxGraces());
            assertEquals(grace == 0 ? 0 : 1, status(db, id).current());
            assertEquals(grace == 0, db.manager.getTopCurrentAsync(10).join().isEmpty());
            assertEquals(grace == 0 ? 1 : 2, db.manager.processClaimAsync(id, "Player", true).join().currentStreak());
            assertEquals(3 - grace, status(db, id).maxGraces());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"9999999999999999999999s", "9223372036854775807w", "9223372036854775807s 1s", "9223372036854775807s", "PT9223372036854775807S"})
    void overflowingPeriodsUseDailyDefault(String period, @TempDir Path dir) throws Exception {
        try (var db = new StreakTestDatabase(dir, null)) {
            db.config.set(BASE + "claim_period", period);
            db.config.set(BASE + "default_grace_per_cycle", 0);
            UUID id = db.insert("Alex", 7, db.clock.instant().getEpochSecond());
            assertEquals(Duration.ofDays(2), db.manager.getStatusAsync(id, "Alex").join().timeUntilReset());
        }
    }

    private static final String BASE = "axrewards.login-streaks.";
    private static final long ANCHOR = Instant.parse("1970-01-05T00:30:00Z").getEpochSecond();
    private static final long FIRST_LONG_CYCLE = (long) Integer.MAX_VALUE + 1;
    @TempDir Path directory;

    @Test
    void maximumClaimPeriodWithSecondResetsKeepsStreakActive() throws Exception {
        try (var db = database()) {
            db.config.set(BASE + "claim_period", "3650d");
            db.config.set(BASE + "grace_reset_period", "1s");
            UUID id = UUID.randomUUID();
            assertEquals(1, db.manager.processClaimAsync(id, "Player", true).join().currentStreak());
            assertNull(status(db, id).timeUntilReset());
            assertEquals(1, db.manager.getTopCurrentAsync(10).join().getFirst().current);
            assertEquals(2, db.manager.processClaimAsync(id, "Player", true).join().currentStreak());
        }
    }

    @Test
    void maximumClaimPeriodWithoutGraceExpiresAtSecondDeadline() throws Exception {
        try (var db = database()) {
            db.config.set(BASE + "claim_period", "3650d");
            db.config.set(BASE + "grace_reset_period", "1s");
            db.config.set(BASE + "default_grace_per_cycle", 0);
            UUID id = UUID.randomUUID();
            db.manager.processClaimAsync(id, "Player", true).join();
            assertEquals(Duration.ofDays(7300), status(db, id).timeUntilReset());
            db.clock.advance(Duration.ofDays(7300));
            assertEquals(0, status(db, id).current());
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {Integer.MAX_VALUE, FIRST_LONG_CYCLE})
    void dailyClaimProjectsDeadlineAcrossIntBoundary(long deadlineCycle) throws Exception {
        Duration untilDeadline = Duration.ofDays(2);
        try (var db = secondCyclesAt(deadlineCycle - untilDeadline.toSeconds())) {
            db.config.set(BASE + "default_grace_per_cycle", 0);
            UUID id = UUID.randomUUID();
            db.manager.processClaimAsync(id, "Player", true).join();
            assertEquals(untilDeadline, status(db, id).timeUntilReset());
        }
    }

    @Test
    void largeCycleSurvivesAdminEditRestartLeaderboardAndClaim() throws Exception {
        UUID id = UUID.randomUUID();
        try (var db = secondCyclesAt(FIRST_LONG_CYCLE)) {
            assertEquals(FIRST_LONG_CYCLE, db.manager.setStreakAsync(id, "Player", 7, true).join().graceWeek);
        }
        try (var db = secondCyclesAt(FIRST_LONG_CYCLE + 2)) {
            db.config.set(BASE + "claim_period", "1s");
            assertEquals(FIRST_LONG_CYCLE, find(db, id).graceWeek);
            var ranked = db.manager.getTopCurrentAsync(5).join().getFirst();
            assertEquals(7, ranked.current);
            assertEquals(FIRST_LONG_CYCLE + 2, ranked.graceWeek);
            assertEquals(8, db.manager.processClaimAsync(id, "Player", true).join().currentStreak());
            assertEquals(FIRST_LONG_CYCLE + 2, find(db, id).graceWeek);
        }
    }

    @Test
    void legacyWeekNormalizesToClaimCycleBeyondIntRange() throws Exception {
        try (var db = secondCyclesAt(FIRST_LONG_CYCLE + 10)) {
            db.config.set(BASE + "claim_period", "1s");
            UUID id = UUID.randomUUID();
            db.insert(id, "Player", 5, 6, db.clock.millis() - 4000, 0, 42);
            assertEquals(FIRST_LONG_CYCLE + 6, find(db, id).graceWeek);
            assertEquals(5, status(db, id).current());
        }
    }

    @Test
    void rewardRecoveryRestoresOriginalLargeCycleAfterRestart() throws Exception {
        UUID id = UUID.randomUUID();
        var target = new StreakTargetResolver.Target(id, "Player", null, null, null, null, null, "Player");
        try (var db = secondCyclesAt(FIRST_LONG_CYCLE)) {
            var interrupted = new LoginStreakManager.RewardRequest("daily", null,
                    streak -> new LoginStreakManager.RewardDelivery(1, List.of("demo")),
                    (delivery, start, journal) -> journal.get().thenCompose(ignored ->
                            CompletableFuture.failedFuture(new IllegalStateException("Interrupted after journaling"))));
            assertThrows(CompletionException.class, () -> db.manager.processRewardAsync(target, true, interrupted).join());
            assertEquals(1, db.manager.pendingRewardsAsync(1).join().size());
        }
        try (var db = secondCyclesAt(FIRST_LONG_CYCLE + 1)) {
            var resume = new LoginStreakManager.RewardRequest("daily", "1/2", null, null);
            assertEquals(1, db.manager.processRewardAsync(target, true, resume).join().currentStreak());
            assertEquals(FIRST_LONG_CYCLE, find(db, id).graceWeek);
        }
    }

    @Test
    void weeklyCyclesStillWorkAfter2038() throws Exception {
        try (var db = database()) {
            db.clock.advance(Duration.between(db.clock.instant(), Instant.parse("2040-01-01T00:00:00Z")));
            UUID id = UUID.randomUUID();
            db.manager.processClaimAsync(id, "Player", true).join();
            assertEquals(1, status(db, id).current());
            assertEquals(Math.floorDiv(now(db) - ANCHOR, 604800L), find(db, id).graceWeek);
        }
    }

    @Test
    void expiredStreakDoesNotReviveAndNextClaimRestartsIt() throws Exception {
        try (var db = database()) {
            UUID id = insert(db, now(db), 2, 604800);
            db.clock.advance(Duration.ofDays(2));
            assertEquals(0, status(db, id).current());
            db.clock.advance(Duration.ofDays(1));
            assertEquals(0, status(db, id).current());
            assertTrue(db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).isEmpty());
            assertEquals(40, db.manager.getTopHighestAsync(10).get(5, TimeUnit.SECONDS).getFirst().highest);
            assertEquals(0, db.manager.processClaimAsync(id, "Player", false).get(5, TimeUnit.SECONDS).currentStreak());
            var claim = db.manager.processClaimAsync(id, "Player", true).get(5, TimeUnit.SECONDS);
            assertEquals(1, claim.currentStreak());
            assertEquals(0, claim.rewardStreak());
            assertEquals(40, claim.highestStreak());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1})
    void countdownIncludesFutureResetsAtAndAroundDeadlines(int offset) throws Exception {
        try (var db = database()) {
            long last = Instant.parse("2026-11-13T00:30:00Z").getEpochSecond() + offset;
            UUID id = insert(db, last, 0, 604800);
            long expiry = last + (offset < 0 ? 6L : 5L) * 86400;
            assertEquals(Duration.ofSeconds(expiry - now(db)), status(db, id).timeUntilReset());
            db.clock.advance(Duration.ofSeconds(expiry - now(db) - 1));
            assertEquals(10, status(db, id).current());
            assertEquals(Duration.ofSeconds(1), status(db, id).timeUntilReset());
            db.clock.advance(Duration.ofSeconds(1));
            assertEquals(0, status(db, id).current());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1})
    void deadlinesAtResetUseTheNewAllowanceButEarlierExpiryStaysExpired(int offset) throws Exception {
        try (var db = database()) {
            long reset = Instant.parse("2026-11-16T00:30:00Z").getEpochSecond();
            UUID id = insert(db, reset - 2 * 86400 + offset, 2, 604800);
            db.clock.advance(Duration.ofSeconds(reset - now(db)));
            assertEquals(offset < 0 ? 0 : 10, status(db, id).current());
            assertEquals(offset > 0 ? 2 : offset == 0 ? 1 : 0, status(db, id).availableGraces());
            db.clock.advance(Duration.ofSeconds(1));
            assertEquals(offset < 0 ? 0 : 10, status(db, id).current());
            if (offset >= 0) assertEquals(1, status(db, id).availableGraces());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void hourlyCyclesSurviveReloadsAndClaimsPersistOnlyCurrentCycleUsage(int capacity) throws Exception {
        try (var db = database()) {
            db.config.set(BASE + "grace_reset_period", "1h");
            db.config.set(BASE + "claim_period", "20m");
            db.config.set(BASE + "player_cache_max_entries", capacity);
            UUID id = insert(db, now(db), 2, 3600);
            long originalCycle = find(db, id).graceWeek;
            assertTrue(originalCycle >= 100000);
            db.clock.advance(Duration.ofMinutes(70));
            var before = status(db, id);
            assertEquals(10, before.current());
            assertEquals(0, before.availableGraces());
            status(db, UUID.randomUUID()); // Evict the player when caching is enabled.
            assertEquals(before, status(db, id));
            assertEquals(originalCycle, find(db, id).graceWeek);
            var ranked = db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).getFirst();
            assertEquals(10, ranked.current);
            assertEquals(2, ranked.graceUsed);
            assertEquals(cycle(now(db), 3600), ranked.graceWeek);
            var claim = db.manager.processClaimAsync(id, "Player", true).get(5, TimeUnit.SECONDS);
            assertEquals(11, claim.currentStreak());
            assertEquals(40, claim.highestStreak());
            status(db, UUID.randomUUID());
            assertEquals(2, find(db, id).graceUsed);
            assertEquals(cycle(now(db), 3600), find(db, id).graceWeek);
        }
    }

    @Test
    void legacyWeekAndMillisecondTimestampNormalizeToTheClaimCycleAfterRollover() throws Exception {
        try (var db = database()) {
            db.config.set(BASE + "player_cache_max_entries", 0);
            long lastClaim = now(db);
            UUID id = UUID.randomUUID();
            db.insert(id, "Player", 10, 40, lastClaim * 1000, 2, 46);
            db.clock.advance(Duration.ofDays(3));
            for (int i = 0; i < 2; i++) {
                assertEquals(cycle(lastClaim, 604800), find(db, id).graceWeek);
                assertEquals(lastClaim, find(db, id).lastClaim);
                assertEquals(0, status(db, id).current());
            }
            UUID fresh = UUID.randomUUID();
            db.insert(fresh, "Fresh", 0, 40, 0, 0, 0);
            assertEquals(cycle(now(db), 604800), find(db, fresh).graceWeek);
            assertEquals(40, db.manager.getStatusAsync(fresh, "Fresh").get(5, TimeUnit.SECONDS).highest());
        }
    }

    @Test
    void pauseProtectsExpiredStreakWithoutIncrementingIt() throws Exception {
        try (var db = database()) {
            UUID id = insert(db, now(db), 2, 604800);
            db.clock.advance(Duration.ofDays(3));
            db.config.set(BASE + "pause", true);
            assertEquals(10, status(db, id).current());
            assertEquals(Duration.ZERO, status(db, id).timeUntilReset());
            var claim = db.manager.processClaimAsync(id, "Player", true).get(5, TimeUnit.SECONDS);
            assertFalse(claim.streakIncremented());
            assertEquals(10, claim.currentStreak());
            assertEquals(40, claim.highestStreak());
            assertEquals(now(db), find(db, id).lastClaim);
        }
    }

    @Test
    void explicitGraceAliasesTakePrecedenceOverDefaultsInTheirExistingOrder() throws Exception {
        try (var db = database()) {
            String[] paths = {BASE + "default_grace_per_cycle", BASE + "grace_per_cycle", BASE + "grace_per_week",
                    "login_streaks.default_grace_per_cycle", "login_streaks.grace_per_cycle", "login_streaks.grace_per_week"};
            for (int i = 0; i < paths.length; i++) db.config.set(paths[i], i + 3);
            for (int i = 0; i < paths.length; i++) {
                assertEquals(i + 3, db.manager.getMaxGracePerCycle());
                db.config.set(paths[i], null);
            }
            assertEquals(2, db.manager.getMaxGracePerCycle());
            db.config.set(BASE + "grace_per_week", -1);
            assertEquals(0, db.manager.getMaxGracePerCycle());
        }
    }

    @Test
    void legacyTimingAndIntervalSettingsOverrideBundledDefaults() throws Exception {
        try (var db = database()) {
            db.config.set("login_streaks.claim_period", "48h");
            db.config.set("login_streaks.grace_reset_period", "14d");
            db.config.set("login_streaks.grace_reset_day", 2);
            db.config.set("login_streaks.grace_reset_time", "1:45");
            db.config.set("login_streaks.leaderboard_update_interval_minutes", 25);
            UUID id = insert(db, now(db), 0, 604800);
            assertEquals(Duration.ofHours(192), status(db, id).timeUntilReset());
            long anchor = Instant.parse("1970-01-06T01:45:00Z").getEpochSecond();
            assertEquals(Duration.ofSeconds(1209600 - Math.floorMod(now(db) - anchor, 1209600)),
                    db.manager.getTimeUntilGraceReset());
            db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS);
            db.clock.advance(Duration.ofMinutes(10));
            db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS);
            assertEquals(1, db.queries.get());
            db.clock.advance(Duration.ofMinutes(15));
            db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS);
            assertEquals(2, db.queries.get());
            db.config.set(BASE + "claim_period", "12h");
            db.config.set(BASE + "grace_reset_period", "7d");
            db.config.set(BASE + "grace_reset_day", 1);
            db.config.set(BASE + "grace_reset_time", "0:30");
            assertEquals(Duration.ofHours(48).minusMinutes(25), status(db, id).timeUntilReset());
            assertEquals(Duration.ofSeconds(604800 - Math.floorMod(now(db) - ANCHOR, 604800)),
                    db.manager.getTimeUntilGraceReset());
            db.config.set(BASE + "leaderboard_update_interval_minutes", 0);
            db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS);
            assertEquals(3, db.queries.get());
        }
    }

    @Test
    void quotedResetTimeIsReadFromYaml() throws Exception {
        try (var db = database()) {
            db.config.loadFromString("axrewards:\n  login-streaks:\n    grace_reset_time: \"18:30\"\n");
            long anchor = Instant.parse("1970-01-05T18:30:00Z").getEpochSecond();
            assertEquals(Duration.ofSeconds(604800 - Math.floorMod(now(db) - anchor, 604800)),
                    db.manager.getTimeUntilGraceReset());
            assertTrue(db.warnings.isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"6:00", "18:30", "\"24:00\""})
    void invalidYamlResetTimeWarnsOnceAndKeepsTheMidnightFallback(String time) throws Exception {
        try (var db = database()) {
            db.config.loadFromString("login_streaks:\n  grace_reset_time: " + time + "\n");
            long anchor = Instant.parse("1970-01-05T00:00:00Z").getEpochSecond();
            var expected = Duration.ofSeconds(604800 - Math.floorMod(now(db) - anchor, 604800));
            assertEquals(expected, db.manager.getTimeUntilGraceReset());
            assertEquals(expected, db.manager.getTimeUntilGraceReset());
            assertEquals(1, db.warnings.size());
            assertTrue(db.warnings.getFirst().getMessage().contains("quoted UTC time"));
        }
    }

    @Test
    void arithmeticProjectionMatchesDeadlineSimulationAcrossPartialAndCompleteCycles() throws Exception {
        try (var db = database()) {
            for (int seconds : new int[]{1800, 3600, 4200}) {
                db.config.set(BASE + "grace_reset_period", seconds + "s");
                for (int period : new int[]{1200, 2400, 6000}) {
                    db.config.set(BASE + "claim_period", period + "s");
                    for (int max = 0; max <= 2; max++) {
                        db.config.set(BASE + "default_grace_per_cycle", max);
                        for (int elapsed : new int[]{0, 2399, 2400, 7200, 21600}) {
                            for (int used = 0; used <= max; used++) {
                                long last = now(db) - elapsed;
                                UUID id = insert(db, last, used, seconds);
                                int activeCycle = cycle(last, seconds), usage = used;
                                boolean expired = false;
                                for (long deadline = last + 2L * period; deadline <= now(db); deadline += period) {
                                    int deadlineCycle = cycle(deadline, seconds);
                                    if (deadlineCycle != activeCycle) usage = 0;
                                    activeCycle = deadlineCycle;
                                    if (++usage > max) expired = true;
                                }
                                if (activeCycle != cycle(now(db), seconds)) usage = 0;
                                var actual = status(db, id);
                                String context = "cycle=" + seconds + ", period=" + period + ", elapsed=" + elapsed + ", used=" + used + ", max=" + max;
                                assertEquals(expired ? 0 : 10, actual.current(), context);
                                assertEquals(expired ? 0 : max - usage, actual.availableGraces(), context);
                                Duration remaining = expired ? Duration.ZERO : null;
                                // Two phase repetitions cover the partial cycle and every future deadline alignment.
                                long next = last + Math.max(2L, elapsed / period + 1L) * period;
                                for (long deadline = next; !expired && deadline <= next + 2L * seconds * period; deadline += period) {
                                    int deadlineCycle = cycle(deadline, seconds);
                                    if (deadlineCycle != activeCycle) usage = 0;
                                    activeCycle = deadlineCycle;
                                    if (++usage > max) { remaining = Duration.ofSeconds(deadline - now(db)); break; }
                                }
                                assertEquals(remaining, actual.timeUntilReset(), context);
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    void decadesOfShortCyclesAreProjectedWithoutIteratingOverThem() throws Exception {
        try (var db = database()) {
            db.config.set(BASE + "grace_reset_period", "2s");
            db.config.set(BASE + "claim_period", "1s");
            UUID id = insert(db, now(db) - Duration.ofDays(40 * 365).toSeconds(), 0, 2);
            assertEquals(10, status(db, id).current());
            db.config.set(BASE + "default_grace_per_cycle", 1);
            assertEquals(0, status(db, id).current());
        }
    }

    @Test
    void leaderboardKeepsCycleSettingsAndLegacyNormalizationFromItsSnapshot() throws Exception {
        var gate = new CompletableFuture<Integer>();
        var requested = new CountDownLatch(1);
        try (var db = new StreakTestDatabase(directory, (id, name) -> {
            requested.countDown();
            return gate;
        })) {
            defaults(db);
            db.config.set(BASE + "grace_reset_period", "1h");
            db.config.set(BASE + "claim_period", "20m");
            db.config.set(BASE + "leaderboard_update_interval_minutes", 0);
            long last = now(db);
            for (int i = 0; i < 65; i++) db.insert(UUID.randomUUID(), "Player" + i, 10, 40, last, 2, 1);
            db.clock.advance(Duration.ofMinutes(70));
            var result = db.manager.getTopCurrentAsync(100);
            assertTrue(requested.await(5, TimeUnit.SECONDS));
            db.config.set(BASE + "grace_reset_period", "2h");
            db.config.set(BASE + "grace_reset_time", "1:30");
            gate.complete(2);
            assertEquals(65, result.get(5, TimeUnit.SECONDS).size());
            assertTrue(db.manager.getTopCurrentAsync(100).get(5, TimeUnit.SECONDS).isEmpty());
        } finally {
            gate.complete(2);
        }
    }

    private StreakTestDatabase secondCyclesAt(long cycle) throws Exception {
        var db = new StreakTestDatabase("jdbc:sqlite:" + directory.resolve("cycles.db"), null, 60_000);
        defaults(db);
        db.config.set(BASE + "grace_reset_period", "1s");
        db.config.set(BASE + "player_cache_max_entries", 0);
        db.clock.advance(Duration.ofSeconds(ANCHOR + cycle - now(db)));
        return db;
    }

    private StreakTestDatabase database() throws Exception {
        var db = new StreakTestDatabase(directory, null);
        defaults(db);
        return db;
    }

    private void defaults(StreakTestDatabase db) throws Exception {
        var config = getClass().getResourceAsStream("/config.yml");
        assertNotNull(config, "Missing config.yml");
        try (var reader = new InputStreamReader(config, StandardCharsets.UTF_8)) {
            db.config.setDefaults(YamlConfiguration.loadConfiguration(reader));
        }
    }

    private UUID insert(StreakTestDatabase db, long last, int used, long seconds) throws Exception {
        UUID id = UUID.randomUUID();
        db.insert(id, "Player", 10, 40, last, used, cycle(last, seconds));
        return id;
    }

    private static int cycle(long time, long seconds) { return Math.toIntExact(Math.floorDiv(time - ANCHOR, seconds)); }
    private static long now(StreakTestDatabase db) { return db.clock.instant().getEpochSecond(); }
    private static PlayerStreak find(StreakTestDatabase db, UUID id) throws Exception {
        return db.manager.findStreakByUuidAsync(id).get(5, TimeUnit.SECONDS);
    }
    private static LoginStreakManager.StreakStatus status(StreakTestDatabase db, UUID id) throws Exception {
        return db.manager.getStatusAsync(id, "Player").get(5, TimeUnit.SECONDS);
    }
}
