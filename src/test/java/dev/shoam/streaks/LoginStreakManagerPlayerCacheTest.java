package dev.shoam.streaks;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class LoginStreakManagerPlayerCacheTest {
    @TempDir Path directory;

    @Test
    void evictsLeastRecentlyUsedRecordAndReloadsPersistedData() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            db.config.set("axrewards.login-streaks.player_cache_max_entries", 2);
            long now = db.clock.instant().getEpochSecond();
            UUID a = db.insert("A", 10, now);
            UUID b = db.insert("B", 20, now);
            UUID c = db.insert("C", 30, now);
            find(db, a);
            find(db, b);
            find(db, a); // A is more recently accessed than B.
            find(db, c);
            assertEquals(2, cache(db).size());
            assertTrue(cache(db).containsKey(a));
            assertFalse(cache(db).containsKey(b));
            db.execute("UPDATE streaks SET username='Changed'");
            assertEquals("A", find(db, a).username);
            assertEquals("Changed", find(db, b).username);
            assertEquals(20, find(db, b).current);
            assertEquals(2, cache(db).size());
            db.manager.setStreakAsync(b, "Changed", 42, true).get(5, TimeUnit.SECONDS);
            find(db, a);
            find(db, c); // Evict B again after its write.
            assertEquals(42, find(db, b).current);
            assertEquals(42, find(db, b).highest);
        }
    }

    @Test
    void disabledCacheStillPersistsClaimsAndDoesNotPersistStatusOnlyPlayers() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            db.config.set("axrewards.login-streaks.player_cache_max_entries", 0);
            UUID uuid = db.insert("A", 3, db.clock.instant().getEpochSecond());
            assertEquals(3, find(db, uuid).current);
            db.execute("UPDATE streaks SET current_streak=7");
            assertEquals(7, find(db, uuid).current);
            UUID statusOnly = UUID.randomUUID();
            assertEquals(0, db.manager.getCurrentStreakAsync(statusOnly, "Unknown").get(5, TimeUnit.SECONDS));
            assertNull(find(db, statusOnly));
            UUID claimant = UUID.randomUUID();
            db.manager.processClaimAsync(claimant, "Claimant", true).get(5, TimeUnit.SECONDS);
            assertEquals(1, find(db, claimant).current);
            assertTrue(cache(db).isEmpty());
        }
    }

    @Test
    void defaultAndNegativeCapBoundStatusOnlyEntriesWithoutCreatingDatabaseRows() throws Exception {
        for (Integer capacity : new Integer[]{null, -1}) {
            try (var db = new StreakTestDatabase(directory, null)) {
                db.config.set("axrewards.login-streaks.player_cache_max_entries", capacity);
                UUID first = UUID.randomUUID();
                db.manager.getStatusAsync(first, "First").get(5, TimeUnit.SECONDS);
                assertNull(find(db, first));
                db.manager.getStatusAsync(first, "Renamed").get(5, TimeUnit.SECONDS);
                assertNull(find(db, first));
                for (int i = 0; i < 4096; i++) {
                    db.manager.getStatusAsync(UUID.randomUUID(), "Player" + i).get(5, TimeUnit.SECONDS);
                }
                assertEquals(4096, cache(db).size());
                assertFalse(cache(db).containsKey(first));
                assertNull(find(db, first));
                try (var statement = db.writer.createStatement(); var result = statement.executeQuery("SELECT COUNT(*) FROM streaks")) {
                    assertTrue(result.next());
                    assertEquals(0, result.getInt(1));
                }
                db.manager.shutdown();
                assertTrue(cache(db).isEmpty());
            }
        }
    }

    @Test void preservingAMissingClaimDoesNotCreateAFictitiousStreak() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            UUID uuid = UUID.randomUUID();
            assertThrows(ExecutionException.class, () -> db.manager.setStreakAsync(uuid, "A", 20, false).get());
            assertNull(find(db, uuid));
            long last = db.manager.setStreakAsync(uuid, "A", 20, true).join().lastClaim;
            db.clock.advance(java.time.Duration.ofHours(1));
            assertEquals(last, db.manager.setStreakAsync(uuid, "A", 25, false).join().lastClaim);
            db.manager.setStreakAsync(uuid, "A", Integer.MAX_VALUE, true).join();
            assertEquals(Integer.MAX_VALUE, db.manager.processClaimAsync(uuid, "A", true).join().currentStreak());
        }
    }

    @Test void stagedClaimDoesNotBlockOtherPlayersOrRaceSamePlayerWrites() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            UUID uuid = db.insert("A", 3, db.clock.instant().getEpochSecond());
            var delivery = new java.util.concurrent.CompletableFuture<Boolean>();
            var pending = db.manager.processClaimAsync(uuid, "A", true, null, null, ignored -> delivery);
            var next = db.manager.processClaimAsync(uuid, "A", true);
            assertEquals(1, db.manager.processClaimAsync(UUID.randomUUID(), "B", true).get(5, TimeUnit.SECONDS).currentStreak());
            assertEquals(3, find(db, uuid).current);
            assertFalse(next.isDone());
            delivery.complete(true);
            assertEquals(4, pending.get(5, TimeUnit.SECONDS).currentStreak());
            assertEquals(5, next.get(5, TimeUnit.SECONDS).currentStreak());
        }
    }

    @Test
    void failedAdminWriteAndClaimRemoveMutatedCacheEntries() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            UUID uuid = db.insert("A", 3, db.clock.instant().getEpochSecond());
            find(db, uuid);
            db.execute("CREATE TRIGGER reject_update BEFORE UPDATE ON streaks BEGIN SELECT RAISE(FAIL, 'Rejected write'); END");
            assertThrows(ExecutionException.class,
                    () -> db.manager.setStreakAsync(uuid, "BadName", 999, true).get(5, TimeUnit.SECONDS));
            assertFalse(cache(db).containsKey(uuid));
            assertEquals("A", find(db, uuid).username);
            assertEquals(3, find(db, uuid).current);
            assertThrows(ExecutionException.class,
                    () -> db.manager.processClaimAsync(uuid, "A", true).get(5, TimeUnit.SECONDS));
            assertFalse(cache(db).containsKey(uuid));
            assertEquals(3, find(db, uuid).current);
            db.execute("DROP TRIGGER reject_update");
            db.manager.processClaimAsync(uuid, "A", true).get(5, TimeUnit.SECONDS);
            assertEquals(4, find(db, uuid).current);
        }
    }

    @Test
    void timestampNormalizationAndOrdinaryLoadsDoNotInvalidateLeaderboards() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            UUID uuid = db.insert("A", 3, db.clock.millis());
            db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS);
            assertEquals(db.clock.instant().getEpochSecond(), find(db, uuid).lastClaim);
            db.manager.getStatusAsync(uuid, "A").get(5, TimeUnit.SECONDS);
            db.manager.getTopCurrentAsync(10).get(5, TimeUnit.SECONDS);
            assertEquals(1, db.queries.get());
        }
    }

    private PlayerStreak find(StreakTestDatabase db, UUID uuid) throws Exception {
        return db.manager.findStreakByUuidAsync(uuid).get(5, TimeUnit.SECONDS);
    }

    @SuppressWarnings("unchecked")
    private Map<UUID, PlayerStreak> cache(StreakTestDatabase db) throws Exception {
        // All callers wait for the DB future before observing its memory-bound invariant.
        var field = LoginStreakManager.class.getDeclaredField("cache");
        field.setAccessible(true);
        return (Map<UUID, PlayerStreak>) field.get(db.manager);
    }
}