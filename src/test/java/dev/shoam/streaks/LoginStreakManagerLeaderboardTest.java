package dev.shoam.streaks;

import dev.shoam.streaks.LoginStreakManager.GraceOverrideResolver;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoginStreakManagerLeaderboardTest {
    @Test void timeoutUsesDisplayDefaultsWithoutStartingMoreProviderCalls() throws Exception {
        var stalled = new CompletableFuture<Integer>();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        try (var db = new StreakTestDatabase(directory, (id, name) -> {
            calls.incrementAndGet();
            return stalled;
        })) {
            db.config.set("axrewards.login-streaks.leaderboard_update_interval_minutes", 0);
            for (int i = 0; i < 16; i++) db.insert("Old" + i, 10, db.clock.instant().getEpochSecond() - 4 * 86400);
            var claim = db.manager.processClaimAsync(UUID.randomUUID(), "Player", true);
            var board = db.manager.getTopCurrentAsync(10);
            org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> claim.get(20, TimeUnit.SECONDS));
            assertTrue(board.get(5, TimeUnit.SECONDS).isEmpty());
            assertTrue(db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).isEmpty());
            assertEquals(9, calls.get()); // One independent claim and eight leaderboard lookups.
            assertFalse(stalled.isDone());
            stalled.complete(3);
            db.barrier();
            assertEquals(16, db.manager.getTopCurrentAsync(100).get(5, TimeUnit.SECONDS).size());
        }
    }

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path directory;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void onlineGracePermissionsMatchStatusWithAndWithoutOfflineResolver(boolean offlineResolver) throws Exception {
        var lookedUp = new java.util.concurrent.CopyOnWriteArrayList<UUID>();
        GraceOverrideResolver resolver = offlineResolver ? (uuid, name) -> {
            lookedUp.add(uuid);
            return CompletableFuture.completedFuture(3);
        } : null;
        try (var db = new StreakTestDatabase(directory, resolver)) {
            db.config.set("axrewards.login-streaks.default_grace_per_cycle", 2);
            long oldClaim = db.clock.instant().getEpochSecond() - 4 * 86_400L - 60;
            UUID boosted = db.insert("Boosted", 30, oldClaim);
            UUID standard = db.insert("Standard", 20, oldClaim);
            UUID offline = db.insert("Offline", 10, oldClaim);
            var player = db.onlinePlayer(boosted, "Boosted", "shamplugin.graces.3");
            var standardPlayer = db.onlinePlayer(standard, "Standard");
            var status = db.manager.getStatusAsync(boosted, "Boosted", player).get(5, TimeUnit.SECONDS);
            assertEquals(30, status.current());
            assertEquals(3, status.maxGraces());
            assertEquals(0, status.availableGraces());
            assertEquals(0, db.manager.getStatusAsync(standard, "Standard", standardPlayer)
                    .get(5, TimeUnit.SECONDS).current());

            var rows = db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS);
            assertEquals(offlineResolver ? List.of("Boosted", "Offline") : List.of("Boosted"), names(rows));
            assertEquals(status.current(), rows.getFirst().current);
            assertEquals(3, rows.getFirst().graceUsed);
            assertEquals(offlineResolver ? List.of(offline) : List.of(), lookedUp);
            assertEquals(1, db.onlineSnapshots.get());
            db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS);
            assertEquals(1, db.onlineSnapshots.get(), "Cached leaderboards should reuse the permission snapshot");
            assertEquals(0, db.manager.findStreakByUuidAsync(boosted).get(5, TimeUnit.SECONDS).graceUsed,
                    "Leaderboard projection must not persist grace usage");

            db.onlinePlayers.clear();
            db.onlinePlayer(boosted, "Boosted", "shamplugin.graces.0");
            db.clock.advance(java.time.Duration.ofMinutes(10));
            assertEquals(offlineResolver ? List.of("Standard", "Offline") : List.of(),
                    names(db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS)));
            assertEquals(2, db.onlineSnapshots.get(), "Refresh must capture changed online permissions");
        }
    }

    @Test void progressKeepsSlowLegacyScansAlive() throws Exception {
        try (var db = new StreakTestDatabase(directory, (id, name) -> CompletableFuture.supplyAsync(
                () -> 2, CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS)), 700L)) {
            long old = db.clock.instant().getEpochSecond() - 2 * 86400;
            for (int i = 0; i < 72; i++) db.insert("Old" + i, 10, old);
            assertEquals(72, db.manager.getTopCurrentAsync(100).get(5, TimeUnit.SECONDS).size());
            assertTrue(db.checkpointReleased());
        }
    }

    @Test void requestsAfterAnEditWaitForAFreshSnapshot() throws Exception {
        var pending = new LinkedBlockingQueue<CompletableFuture<Integer>>();
        try (var db = new StreakTestDatabase(directory, (id, name) -> {
            var lookup = new CompletableFuture<Integer>();
            pending.add(lookup);
            return lookup;
        })) {
            var id = db.insert("Alex", 5, db.clock.instant().getEpochSecond() - 172800);
            var before = db.manager.getTopCurrentAsync(1);
            var grace = take(pending, 1).getFirst();
            db.manager.setStreakAsync(id, "Alex", 9, true).join();
            var after = db.manager.getTopCurrentAsync(1);
            grace.complete(2);
            assertEquals(5, before.get(5, TimeUnit.SECONDS).getFirst().current);
            assertEquals(9, after.get(5, TimeUnit.SECONDS).getFirst().current);
        }
    }

    @Test
    void concurrentWritesFinishStableSnapshotAndHighestDoesNotWaitForPermissions() throws Exception {
        var pending = new LinkedBlockingQueue<CompletableFuture<Integer>>();
        try (var db = new StreakTestDatabase(directory, (uuid, name) -> {
            var lookup = new CompletableFuture<Integer>();
            pending.add(lookup);
            return lookup;
        })) {
            long oldClaim = db.clock.instant().getEpochSecond() - 2 * 86_400 - 60;
            UUID movingPlayer = null;
            for (int i = 0; i < 130; i++) {
                UUID uuid = db.insert("Player" + i, i + 1, oldClaim);
                if (i == 0) movingPlayer = uuid;
            }
            var current = db.manager.getTopCurrentAsync(100);
            var concurrent = db.manager.getTopCurrentAsync(10);
            List<PlayerStreak> highest = db.manager.getTopHighestAsync(100).get(5, TimeUnit.SECONDS);
            assertEquals("Player129", highest.getFirst().username);
            org.junit.jupiter.api.Assertions.assertFalse(current.isDone());
            var firstBatch = take(pending, 8);
            assertEquals(64, db.rowsRead.get(), "Only one batch should be retained while permissions wait");
            db.manager.setStreakAsync(movingPlayer, "Player0", 999, true).get(5, TimeUnit.SECONDS);
            firstBatch.forEach(lookup -> lookup.complete(2));
            for (int batch = 1; batch < 16; batch++) {
                var lookups = take(pending, 8);
                db.manager.setStreakAsync(movingPlayer, "Player0", 999 + batch, true).get(5, TimeUnit.SECONDS);
                lookups.forEach(lookup -> lookup.complete(2));
            }
            List<PlayerStreak> snapshot = current.get(5, TimeUnit.SECONDS);
            assertEquals(100, snapshot.size());
            assertEquals(100, snapshot.stream().map(row -> row.uuid).distinct().count());
            assertEquals("Player129", snapshot.getFirst().username);
            assertEquals("Player30", snapshot.getLast().username);
            assertEquals(names(snapshot.subList(0, 10)), names(concurrent.get(5, TimeUnit.SECONDS)));
            assertEquals(1, db.queries.get(), "Concurrent current requests must share a cursor");
            assertTrue(db.checkpointReleased());
            var refreshed = db.manager.getTopCurrentAsync(100);
            // The edited player has a fresh claim and no longer needs a grace lookup.
            for (int i = 0; i < 127; i++) take(pending, 1).getFirst().complete(2);
            assertEquals(1014, refreshed.get(5, TimeUnit.SECONDS).getFirst().current);
            assertEquals(1014, db.manager.getTopHighestAsync(100).get(5, TimeUnit.SECONDS).getFirst().highest);
            assertTrue(pending.isEmpty());
        }
    }

    @Test
    void claimsHonorIntervalWhileAdminAndNameChangesInvalidate() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            UUID uuid = db.insert("Alex", 10, db.clock.instant().getEpochSecond());
            assertEquals(10, db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).getFirst().current);
            assertEquals(10, db.manager.getTopHighestAsync(10).get(5, TimeUnit.SECONDS).getFirst().highest);
            assertEquals(11, db.manager.processClaimAsync(uuid, "Alex", true).get(5, TimeUnit.SECONDS).currentStreak());
            assertEquals(10, db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).getFirst().current);
            assertEquals(10, db.manager.getTopHighestAsync(10).get(5, TimeUnit.SECONDS).getFirst().highest);
            assertEquals(1, db.queries.get());
            db.clock.advance(java.time.Duration.ofMinutes(10));
            assertEquals(11, db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).getFirst().current);
            assertEquals(11, db.manager.getTopHighestAsync(10).get(5, TimeUnit.SECONDS).getFirst().highest);
            db.manager.setStreakAsync(uuid, "Alex", 20, true).get(5, TimeUnit.SECONDS);
            assertEquals(20, db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).getFirst().current);
            assertEquals(20, db.manager.getTopHighestAsync(10).get(5, TimeUnit.SECONDS).getFirst().highest);
            db.manager.findStreakByUuidAsync(uuid, "Renamed").get(5, TimeUnit.SECONDS);
            assertEquals("Renamed", db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).getFirst().username);
            assertEquals("Renamed", db.manager.getTopHighestAsync(10).get(5, TimeUnit.SECONDS).getFirst().username);
            db.manager.getStatusAsync(uuid, "Again").get(5, TimeUnit.SECONDS);
            assertEquals("Again", db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).getFirst().username);
            db.config.set("axrewards.login-streaks.leaderboard_update_interval_minutes", 0);
            db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS);
            int queries = db.queries.get();
            db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS);
            assertEquals(queries + 1, db.queries.get());
        }
    }

    @Test
    void largeFreshLeaderboardReadsOnlyCandidatesAndReturnsDefensiveCopies() throws Exception {
        var lookups = new java.util.concurrent.atomic.AtomicInteger();
        try (var db = new StreakTestDatabase(directory, (uuid, name) -> {
            lookups.incrementAndGet();
            return CompletableFuture.completedFuture(2);
        })) {
            db.writer.setAutoCommit(false);
            for (int i = 0; i < 10_000; i++) db.insert("Player" + i, i + 1, db.clock.instant().getEpochSecond());
            db.writer.commit();
            db.writer.setAutoCommit(true);
            var rows = db.manager.getTopCurrentAsync(100).get(5, TimeUnit.SECONDS);
            assertEquals(100, rows.size());
            assertEquals(10_000, rows.getFirst().current);
            assertEquals(9_901, rows.getLast().current);
            assertEquals(128, db.rowsRead.get());
            assertEquals(0, lookups.get());
            rows.getFirst().username = "Mutated";
            assertEquals("Player9999", db.manager.getTopCurrentAsync(1).get(5, TimeUnit.SECONDS).getFirst().username);
            assertEquals(128, db.rowsRead.get());
            try (var statement = db.writer.createStatement();
                 var plan = statement.executeQuery("EXPLAIN QUERY PLAN SELECT * FROM streaks WHERE current_streak > 0 ORDER BY current_streak DESC, username COLLATE NOCASE ASC")) {
                assertTrue(plan.next());
                assertTrue(plan.getString("detail").contains("idx_streaks_current_leaderboard"));
                assertFalse(plan.getString("detail").contains("TEMP"));
            }
            assertTrue(db.checkpointReleased());
        }
    }

    @Test
    void projectedRankingMatchesFullStatusProjectionAcrossPages() throws Exception {
        var overrides = new java.util.HashMap<UUID, Integer>();
        try (var db = new StreakTestDatabase(directory,
                (uuid, name) -> CompletableFuture.completedFuture(overrides.getOrDefault(uuid, -1)))) {
            long now = db.clock.instant().getEpochSecond();
            for (int i = 0; i < 260; i++) {
                UUID uuid = UUID.randomUUID();
                long claim = i % 13 == 0 ? 0 : now - (i % 7) * 86_400L - 60;
                if (i % 11 == 0) claim *= 1000; // Legacy millisecond timestamps.
                db.insert(uuid, i % 2 == 0 ? "a" + i : "Z" + i, 1 + i % 45,
                        100 + i, claim, i % 3, i % 2 == 0 ? 1 : 2960);
                overrides.put(uuid, i % 5 == 0 ? -1 : i % 4);
            }
            for (boolean pause : List.of(false, true)) {
                db.config.set("axrewards.login-streaks.pause", pause);
                db.config.set("axrewards.login-streaks.leaderboard_update_interval_minutes", 0);
                List<PlayerStreak> expected = new ArrayList<>();
                try (var statement = db.writer.createStatement(); var result = statement.executeQuery("SELECT * FROM streaks")) {
                    while (result.next()) {
                        UUID uuid = UUID.fromString(result.getString("uuid"));
                        PlayerStreak row = db.manager.findStreakByUuidAsync(uuid).get(5, TimeUnit.SECONDS);
                        var status = db.manager.getExistingStatusAsync(row, null).get(5, TimeUnit.SECONDS);
                        if (status.current() > 0) {
                            row.current = status.current();
                            expected.add(row);
                        }
                    }
                }
                expected.sort(LoginStreakManager.CURRENT_LEADERBOARD_ORDER);
                assertEquals(names(expected.stream().limit(100).toList()),
                        names(db.manager.getTopCurrentAsync(100).get(5, TimeUnit.SECONDS)));
                assertTrue(db.checkpointReleased());
            }
        }
    }

    @Test
    void failurePreservesCompleteCacheUsesCooldownAndRecovers() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            for (int i = 0; i < 150; i++) db.insert("Player" + i, i + 1, db.clock.instant().getEpochSecond());
            var expected = names(db.manager.getTopCurrentAsync(100).get(5, TimeUnit.SECONDS));
            db.clock.advance(java.time.Duration.ofMinutes(10));
            db.failAfterRows.set(db.rowsRead.get() + 70); // Fail after the first batch has contributed candidates.
            assertEquals(expected, names(db.manager.getTopCurrentAsync(100).get(5, TimeUnit.SECONDS)));
            assertTrue(db.checkpointReleased());
            int queries = db.queries.get();
            assertEquals(expected, names(db.manager.getTopCurrentAsync(100).get(5, TimeUnit.SECONDS)));
            assertEquals(queries, db.queries.get());
            assertEquals(1, db.warnings.size());
            db.failAfterRows.set(Integer.MAX_VALUE);
            db.clock.advance(java.time.Duration.ofSeconds(5));
            assertEquals(expected, names(db.manager.getTopCurrentAsync(100).get(5, TimeUnit.SECONDS)));
            assertEquals(queries + 1, db.queries.get());
        }
    }

    @Test
    void timeoutReleasesSnapshotAndBoundsUnfinishedBackendCallsAcrossRetries() throws Exception {
        var pending = new LinkedBlockingQueue<CompletableFuture<Integer>>();
        try (var db = new StreakTestDatabase(directory, (uuid, name) -> {
            var lookup = new CompletableFuture<Integer>();
            pending.add(lookup);
            return lookup;
        }, 500L)) {
            long old = db.clock.instant().getEpochSecond() - 2 * 86_400 - 60;
            for (int i = 0; i < 20; i++) db.insert("Player" + i, i + 1, old);
            var first = db.manager.getTopCurrentAsync(10);
            var backend = take(pending, 8);
            assertTimeoutFailure(first);
            assertTrue(db.checkpointReleased());
            int queries = db.queries.get();
            assertTimeoutFailure(db.manager.getTopCurrentAsync(10));
            assertEquals(queries, db.queries.get(), "Cold failures must also observe the cooldown");
            db.clock.advance(java.time.Duration.ofSeconds(5));
            assertTimeoutFailure(db.manager.getTopCurrentAsync(10));
            assertTrue(pending.isEmpty(), "Timed-out backend loads must still occupy their eight slots");
            assertTrue(db.checkpointReleased());
            assertEquals(2, db.warnings.size());
            backend.forEach(lookup -> lookup.complete(2));
            db.barrier();
            db.clock.advance(java.time.Duration.ofSeconds(5));
            var recovery = db.manager.getTopCurrentAsync(10);
            for (int i = 0; i < 20; i++) take(pending, 1).getFirst().complete(2);
            assertEquals(10, recovery.get(5, TimeUnit.SECONDS).size());
            assertTrue(db.checkpointReleased());
        }
    }

    @Test
    void timeoutFallsBackToPreviousCacheAndShutdownCompletesWaitingRequests() throws Exception {
        var block = new java.util.concurrent.atomic.AtomicBoolean();
        var pending = new LinkedBlockingQueue<CompletableFuture<Integer>>();
        try (var db = new StreakTestDatabase(directory, (uuid, name) -> {
            if (!block.get()) return CompletableFuture.completedFuture(2);
            var lookup = new CompletableFuture<Integer>();
            pending.add(lookup);
            return lookup;
        }, 500L)) {
            db.insert("Alex", 10, db.clock.instant().getEpochSecond() - 2 * 86_400 - 60);
            assertEquals(10, db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).getFirst().current);
            block.set(true);
            db.clock.advance(java.time.Duration.ofMinutes(10));
            var timeout = db.manager.getTopCurrentAsync(10);
            var backend = take(pending, 1).getFirst();
            assertEquals(10, timeout.get(5, TimeUnit.SECONDS).getFirst().current);
            assertTrue(db.checkpointReleased());
            backend.complete(2);
            db.barrier();
            db.clock.advance(java.time.Duration.ofSeconds(5));
            var waiting = db.manager.getTopCurrentAsync(10);
            backend = take(pending, 1).getFirst();
            db.manager.shutdown();
            org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> waiting.get(5, TimeUnit.SECONDS));
            assertTrue(db.reader.isClosed());
            assertTrue(db.writer.isClosed());
            backend.complete(2); // Late callbacks must not touch closed JDBC resources.
            org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> db.manager.getTopHighestAsync(10).get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void emptySnapshotAndNonpositiveLimitsNeedNoPermissions() throws Exception {
        try (var db = new StreakTestDatabase(directory, (uuid, name) -> {
            throw new AssertionError("Empty leaderboard must not load permissions");
        })) {
            assertTrue(db.manager.getTopCurrentAsync(0).get(5, TimeUnit.SECONDS).isEmpty());
            assertTrue(db.manager.getTopHighestAsync(-1).get(5, TimeUnit.SECONDS).isEmpty());
            assertEquals(0, db.queries.get());
            assertTrue(db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).isEmpty());
            assertTrue(db.manager.getTopHighestAsync(10).get(5, TimeUnit.SECONDS).isEmpty());
        }
    }

    private List<CompletableFuture<Integer>> take(LinkedBlockingQueue<CompletableFuture<Integer>> pending, int count)
            throws Exception {
        var batch = new ArrayList<CompletableFuture<Integer>>();
        for (int i = 0; i < count; i++) {
            var lookup = pending.poll(5, TimeUnit.SECONDS);
            assertNotNull(lookup);
            batch.add(lookup);
        }
        return batch;
    }

    @Test
    void zeroIntervalSharesConcurrentRequestsAndCancellationDoesNotCancelRefresh() throws Exception {
        var pending = new LinkedBlockingQueue<CompletableFuture<Integer>>();
        try (var db = new StreakTestDatabase(directory, (uuid, name) -> {
            var result = new CompletableFuture<Integer>();
            pending.add(result);
            return result;
        })) {
            db.config.set("axrewards.login-streaks.leaderboard_update_interval_minutes", 0);
            db.insert("Alex", 10, db.clock.instant().getEpochSecond() - 2 * 86_400 - 60);
            var first = db.manager.getTopCurrentAsync(10);
            var backend = take(pending, 1).getFirst();
            var second = db.manager.getTopCurrentAsync(10);
            var cancelled = db.manager.getTopCurrentAsync(10);
            db.barrier();
            cancelled.cancel(false);
            backend.complete(2);
            assertEquals(names(first.get(5, TimeUnit.SECONDS)), names(second.get(5, TimeUnit.SECONDS)));
            assertEquals(1, db.queries.get());
            var next = db.manager.getTopCurrentAsync(10);
            take(pending, 1).getFirst().complete(2);
            assertEquals(1, next.get(5, TimeUnit.SECONDS).size());
            assertEquals(2, db.queries.get());
        }
    }

    @Test
    void tiesAcrossBatchBoundariesAreFullyScannedAndSortedByName() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            List<PlayerStreak> expected = new ArrayList<>();
            for (int i = 249; i >= 0; i--) {
                String name = (i % 3 == 0 ? "ä" : i % 3 == 1 ? "Z" : "a") + String.format("%03d", i);
                UUID uuid = db.insert(name, 42, db.clock.instant().getEpochSecond());
                expected.add(new PlayerStreak(uuid, name, 42, 42, 0, 0, 0));
            }
            expected.sort(LoginStreakManager.CURRENT_LEADERBOARD_ORDER);
            assertEquals(names(expected.subList(0, 100)), names(db.manager.getTopCurrentAsync(100).get(5, TimeUnit.SECONDS)));
            assertEquals(250, db.rowsRead.get(), "Score ties must not trigger early termination");
        }
    }

    @Test
    void refreshCapturesTimePauseAndGraceSettingsAcrossAllBatches() throws Exception {
        var pending = new LinkedBlockingQueue<CompletableFuture<Integer>>();
        var immediate = new java.util.concurrent.atomic.AtomicBoolean();
        try (var db = new StreakTestDatabase(directory, (uuid, name) -> {
            if (immediate.get()) return CompletableFuture.completedFuture(0);
            var result = new CompletableFuture<Integer>();
            pending.add(result);
            return result;
        })) {
            long old = db.clock.instant().getEpochSecond() - 2 * 86_400 - 60;
            for (int i = 0; i < 130; i++) db.insert("Player" + i, i + 1, old);
            var result = db.manager.getTopCurrentAsync(100);
            var batch = take(pending, 8);
            db.config.set("axrewards.login-streaks.pause", true);
            db.config.set("axrewards.login-streaks.claim_period", "1h");
            db.clock.advance(java.time.Duration.ofDays(14));
            batch.forEach(lookup -> lookup.complete(0));
            for (int i = 8; i < 130; i++) take(pending, 1).getFirst().complete(0);
            assertTrue(result.get(5, TimeUnit.SECONDS).isEmpty(), "The in-flight snapshot must retain pause=false");
            immediate.set(true);
            assertEquals(100, db.manager.getTopCurrentAsync(100).get(5, TimeUnit.SECONDS).size());
        }
    }

    @Test
    void identityReconciliationUpdatesBothBoardsAndParksTheOriginalBedrockRow() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            UUID java = db.insert("Java", 10, db.clock.instant().getEpochSecond());
            UUID bedrock = db.insert(".Bedrock", 20, db.clock.instant().getEpochSecond() + 1);
            db.manager.findStreakByUuidAsync(bedrock).get(5, TimeUnit.SECONDS);
            assertEquals(2, db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).size());
            assertEquals(2, db.manager.getTopHighestAsync(10).get(5, TimeUnit.SECONDS).size());
            db.manager.findStreakByUuidAsync(java, "Java", bedrock).get(5, TimeUnit.SECONDS);
            assertEquals(List.of("Java"), names(db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS)));
            assertEquals(List.of("Java"), names(db.manager.getTopHighestAsync(10).get(5, TimeUnit.SECONDS)));
            assertEquals(20, db.manager.findStreakByUuidAsync(bedrock).get(5, TimeUnit.SECONDS).current);
            db.manager.findStreakByUuidAsync(bedrock, ".Bedrock", bedrock).get(5, TimeUnit.SECONDS);
            assertEquals(2, db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS).size());
            assertEquals(2, db.manager.getTopHighestAsync(10).get(5, TimeUnit.SECONDS).size());
        }
    }

    @Test
    void highestFailureHasIndependentFallbackCooldownAndRecovery() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            db.insert("Alex", 10, db.clock.instant().getEpochSecond());
            assertEquals(10, db.manager.getTopHighestAsync(100).get(5, TimeUnit.SECONDS).getFirst().highest);
            assertEquals(0, db.queries.get(), "Highest requests must not open a current-streak cursor");
            db.clock.advance(java.time.Duration.ofMinutes(10));
            db.execute("DROP TABLE streaks");
            assertEquals(10, db.manager.getTopHighestAsync(100).get(5, TimeUnit.SECONDS).getFirst().highest);
            assertEquals(10, db.manager.getTopHighestAsync(100).get(5, TimeUnit.SECONDS).getFirst().highest);
            assertEquals(1, db.warnings.size());
            LoginStreakManager.initializeSchema(db.writer);
            db.insert("Bea", 20, db.clock.instant().getEpochSecond());
            db.clock.advance(java.time.Duration.ofSeconds(5));
            assertEquals(20, db.manager.getTopHighestAsync(100).get(5, TimeUnit.SECONDS).getFirst().highest);
            assertEquals(0, db.queries.get());
        }
    }

    private void assertTimeoutFailure(CompletableFuture<?> future) {
        var failure = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                () -> future.get(5, TimeUnit.SECONDS));
        org.junit.jupiter.api.Assertions.assertInstanceOf(java.util.concurrent.TimeoutException.class, failure.getCause());
    }

    @Test
    void retainsAllCandidatesWhenFewerThanCapacity() {
        List<PlayerStreak> candidates = List.of(streak("Alex", 4, 9), streak("Bea", 7, 8));

        List<PlayerStreak> result = select(candidates, LoginStreakManager.CURRENT_LEADERBOARD_ORDER);

        assertEquals(List.of("Bea", "Alex"), names(result));
    }

    @Test
    void retainsExactlyTheBestHundredFromMoreThanCapacity() {
        List<PlayerStreak> candidates = new ArrayList<>();
        for (int value = 0; value < 150; value++) {
            candidates.add(streak(String.format("Player%03d", value), value, value));
        }

        List<PlayerStreak> result = select(candidates, LoginStreakManager.CURRENT_LEADERBOARD_ORDER);

        assertEquals(100, result.size());
        assertEquals("Player149", result.getFirst().username);
        assertEquals("Player050", result.getLast().username);
    }

    @Test
    void matchesThePreviousFullSortAfterProjectionAndBreaksTiesByName() {
        List<PlayerStreak> projected = new ArrayList<>();
        for (int value = 0; value < 125; value++) {
            PlayerStreak candidate = streak(String.format("Player%03d", value), value, value);
            candidate.current = value % 3 == 0 ? 0 : value - 5;
            if (candidate.current > 0) {
                projected.add(candidate);
            }
        }
        projected.add(streak("zeta", 42, 42));
        projected.add(streak("Alpha", 42, 42));

        List<PlayerStreak> expected = projected.stream()
                .sorted(LoginStreakManager.CURRENT_LEADERBOARD_ORDER)
                .limit(100)
                .toList();
        List<PlayerStreak> result = select(projected, LoginStreakManager.CURRENT_LEADERBOARD_ORDER);

        assertEquals(names(expected), names(result));
        assertTrue(names(result).indexOf("Alpha") < names(result).indexOf("zeta"));
    }

    @Test
    void highestStreakSelectionMatchesThePreviousFullSort() {
        List<PlayerStreak> candidates = new ArrayList<>();
        for (int value = 0; value < 125; value++) {
            candidates.add(streak(String.format("Player%03d", value), 0, value));
        }

        List<PlayerStreak> expected = candidates.stream()
                .sorted(LoginStreakManager.HIGHEST_LEADERBOARD_ORDER)
                .limit(100)
                .toList();

        assertEquals(names(expected), names(select(candidates, LoginStreakManager.HIGHEST_LEADERBOARD_ORDER)));
    }

    private List<PlayerStreak> select(List<PlayerStreak> candidates, Comparator<PlayerStreak> order) {
        PriorityQueue<PlayerStreak> top = new PriorityQueue<>(100, order.reversed());
        for (PlayerStreak candidate : candidates) {
            LoginStreakManager.offerTopCandidate(top, candidate, order);
        }
        return LoginStreakManager.sortedTopCandidates(top, order);
    }

    private PlayerStreak streak(String username, int current, int highest) {
        return new PlayerStreak(UUID.randomUUID(), username, current, highest, 0, 0, 0);
    }

    private List<String> names(List<PlayerStreak> streaks) {
        return streaks.stream().map(streak -> streak.username).toList();
    }
}
