package dev.shoam.streaks;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoginStreakSchemaMigrationTest {
    @ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void explicitResetClearsTransferCooldown(boolean admin) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var ids = ids();
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            db.insert(ids.bedrock(), ".Bedrock", 9, 9, db.clock.instant().getEpochSecond(), 0, 1);
            assertTrue(db.manager.processClaimAsync(ids.java(), "Java", true, null, ids.bedrock()).join().transferCooldown());
            if (admin) db.manager.setStreakAsync(ids.java(), "Java", 0, true).join();
            else {
                db.config.set(LoginStreakManager.STREAK_LINKING_TYPE_SETTING, "reset");
                db.manager.findStreakByUuidAsync(ids.java(), "Java", UUID.randomUUID()).join();
            }
            assertEquals(1, db.manager.processClaimAsync(ids.java(), "Java", true).join().currentStreak());
        }
    }

    @TempDir Path directory;

    @Test void transferredSnapshotMustAlsoSurviveDestinationGrace() throws Exception {
        var ids = ids();
        try (var db = new StreakTestDatabase(directory, (id, name) ->
                java.util.concurrent.CompletableFuture.completedFuture(id.equals(ids.bedrock()) ? 3 : 0))) {
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            db.manager.processClaimAsync(ids.bedrock(), ".Bedrock", true).join();
            db.clock.advance(Duration.ofDays(2));
            var linked = db.manager.findStreakByUuidAsync(ids.java(), "Java", ids.bedrock()).join();
            assertEquals(0, linked.current);
            assertEquals(1, linked.highest);
        }
    }

    @Test void highestDoesNotReviveExpiredBedrockProgressOnANewJavaProfile() throws Exception {
        var ids = ids();
        try (var db = new StreakTestDatabase(directory, (id, name) ->
                java.util.concurrent.CompletableFuture.completedFuture(id.equals(ids.bedrock()) ? 0 : 3))) {
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            db.insert(ids.bedrock(), ".Bedrock", 20, 25, db.clock.instant().getEpochSecond() - 172800, 0, 1);
            var linked = db.manager.findStreakByUuidAsync(ids.java(), "Java", ids.bedrock()).join();
            assertEquals(0, linked.current);
            assertEquals(25, linked.highest);
            assertEquals(1, db.manager.processClaimAsync(ids.java(), "Java", true).join().currentStreak());
        }
    }

    @Test void highestUsesOnlineAndOfflineGraceOverridesBeforeReplacingJavaProgress() throws Exception {
        var ids = ids();
        try (var db = new StreakTestDatabase(directory, (id, name) ->
                java.util.concurrent.CompletableFuture.completedFuture(id.equals(ids.bedrock()) ? 0 : 2))) {
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            long now = db.clock.instant().getEpochSecond();
            db.insert(ids.java(), "Java", 10, 10, now - 4 * 86400, 0, 1);
            db.insert(ids.bedrock(), ".Bedrock", 20, 20, now - 2 * 86400, 0, 1);
            db.onlinePlayer(ids.java(), "Java", "shamplugin.graces.3");
            var linked = db.manager.findStreakByUuidAsync(ids.java(), "Java", ids.bedrock()).join();
            assertEquals(10, linked.current);
            assertEquals(20, linked.highest);
        }
    }

    @Test
    void recentBedrockClaimCannotAdvanceTransferredStreakAgainEvenAfterUnlink() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var ids = ids();
            long now = db.clock.instant().getEpochSecond();
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            db.insert(ids.java(), "JavaName", 7, 12, now - 86_400, 0, 2967);
            db.insert(ids.bedrock(), ".Bedrock", 14, 14, now, 0, 2967);

            var first = db.manager.processClaimAsync(ids.java(), "JavaName", true, null, ids.bedrock()).join();
            assertTrue(first.transferCooldown());
            assertFalse(first.streakIncremented());
            assertEquals(14, first.currentStreak());
            assertFalse(db.manager.processClaimAsync(ids.java(), "JavaName", false).join().transferCooldown());

            db.manager.findStreakByUuidAsync(ids.bedrock(), ".Bedrock", ids.bedrock()).join();
            assertTrue(db.manager.processClaimAsync(ids.java(), "JavaName", true).join().transferCooldown());
            assertEquals(now, db.manager.findStreakByUuidAsync(ids.java()).join().lastClaim);
            db.clock.advance(Duration.ofDays(1));
            var next = db.manager.processClaimAsync(ids.java(), "JavaName", true).join();
            assertFalse(next.transferCooldown());
            assertEquals(15, next.currentStreak());
        }
    }

    @Test
    void disablingTransfersIgnoresAnExistingTransferCooldown() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var ids = ids();
            long now = db.clock.instant().getEpochSecond();
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            db.config.set(LoginStreakManager.STREAK_LINKING_TYPE_SETTING, "bedrock");
            db.insert(ids.bedrock(), ".Bedrock", 9, 14, now, 0, 2967);

            assertTrue(db.manager.processClaimAsync(ids.java(), "JavaName", true, null, ids.bedrock()).join().transferCooldown());
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, false);
            var claim = db.manager.processClaimAsync(ids.java(), "JavaName", true).join();
            assertFalse(claim.transferCooldown());
            assertEquals(10, claim.currentStreak());
        }
    }

    @Test
    void transfersAreOffByDefaultEvenWhenATypeIsConfigured() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var ids = ids();
            long now = db.clock.instant().getEpochSecond();
            db.config.set(LoginStreakManager.STREAK_LINKING_TYPE_SETTING, "reset");
            db.insert(ids.java(), "JavaName", 7, 12, now, 0, 2967);
            db.insert(ids.bedrock(), ".Bedrock", 9, 14, now, 0, 2967);

            var linked = db.manager.findStreakByUuidAsync(ids.java(), "JavaName", ids.bedrock()).join();
            assertEquals(7, linked.current);
            assertEquals(9, db.manager.findStreakByUuidAsync(ids.bedrock()).join().current);
            assertNull(linkedJavaUuid(db.writer, ids.bedrock()));
        }
    }

    @ParameterizedTest
    @CsvSource({",10,30,1", "highest,10,30,1", "merge,7,30,2", "java,10,22,1", "bedrock,7,30,2", "reset,0,0,0"})
    void configuredPolicyRunsOnceAndPreservesTheOriginalBedrockRecord(
            String policy, int current, int highest, int used) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var ids = ids();
            long now = db.clock.instant().getEpochSecond();
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            if (policy != null) db.config.set(LoginStreakManager.STREAK_LINKING_TYPE_SETTING, policy);
            db.insert(ids.java(), "JavaName", 10, 22, now - 3600, 1, 2967);
            db.insert(ids.bedrock(), ".Bedrock", 7, 30, now, 2, 2967);

            var linked = db.manager.findStreakByUuidAsync(ids.java(), "JavaName", ids.bedrock()).join();
            if (current == 0) {
                assertNull(linked);
            } else {
                assertEquals(current, linked.current);
                assertEquals(highest, linked.highest);
                assertEquals(used, linked.graceUsed);
                assertEquals(used == 1 ? now - 3600 : now, linked.lastClaim);
            }

            db.manager.setStreakAsync(ids.java(), "JavaName", 41, true).join();
            assertEquals(41, db.manager.findStreakByUuidAsync(ids.java(), "JavaName", ids.bedrock()).join().current);
            var unlinked = db.manager.findStreakByUuidAsync(ids.bedrock(), ".Bedrock", ids.bedrock()).join();
            assertEquals(7, unlinked.current);
            assertEquals(30, unlinked.highest);
            assertEquals(2, unlinked.graceUsed);
            assertEquals(now, unlinked.lastClaim);
            assertEquals(41, db.manager.findStreakByUuidAsync(ids.java()).join().current);
            assertNull(linkedJavaUuid(db.writer, ids.bedrock()));
        }
    }

    @Test
    void highestPrefersAnActiveStreakAndRelinkingNeverCopiesFromTheOldJavaProfile() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var ids = ids();
            long now = db.clock.instant().getEpochSecond();
            UUID secondJava = UUID.randomUUID();
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            db.insert(ids.java(), "JavaName", 25, 25, now - Duration.ofDays(30).toSeconds(), 0, 1);
            db.insert(ids.bedrock(), ".Bedrock", 7, 9, now, 0, 1);

            var linked = db.manager.findStreakByUuidAsync(ids.java(), "JavaName", ids.bedrock()).join();
            assertEquals(7, linked.current);
            assertEquals(25, linked.highest);
            db.manager.setStreakAsync(ids.java(), "JavaName", 41, true).join();

            var relinked = db.manager.findStreakByUuidAsync(secondJava, "OtherJava", ids.bedrock()).join();
            assertEquals(7, relinked.current);
            assertEquals(9, relinked.highest);
            assertEquals(41, db.manager.findStreakByUuidAsync(ids.java()).join().current);
            assertEquals(7, db.manager.findStreakByUuidAsync(ids.bedrock()).join().current);
        }
    }

    @Test
    void unlinkWithNoSavedBedrockStreakDoesNotCreateOneFromJavaHistory() throws Exception {
        try (Connection connection = initializedDatabase()) {
            UUIDs ids = ids();
            insertStreak(connection, ids.java(), "JavaName", 14, 20, 1_700_000_000L, 0, 2967);
            assertTrue(merge(connection, ids));
            assertTrue(LoginStreakManager.reconcileUnlinkedIdentity(connection, ids.bedrock()));
            assertNull(readStreak(connection, ids.bedrock()));
            assertEquals(14, requireStreak(connection, ids.java()).current);
            assertNull(linkedJavaUuid(connection, ids.bedrock()));
        }
    }

    @Test
    void existingUuidKeyedDatabaseKeepsRowsAndDropsOnlyTheObsoleteUsernameIndex() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:")) {
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("""
                        CREATE TABLE streaks (
                            uuid TEXT PRIMARY KEY,
                            username TEXT,
                            current_streak INTEGER,
                            highest_streak INTEGER,
                            last_claim BIGINT,
                            grace_used INTEGER,
                            grace_week INTEGER
                        )
                        """);
                statement.executeUpdate("CREATE INDEX idx_streaks_username_nocase ON streaks (username COLLATE NOCASE)");
                statement.executeUpdate("""
                        INSERT INTO streaks
                        (uuid, username, current_streak, highest_streak, last_claim, grace_used, grace_week)
                        VALUES ('11111111-2222-3333-4444-555555555555', 'OldName', 12, 25, 1700000000, 1, 42)
                        """);
            }

            LoginStreakManager.initializeSchema(connection);

            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT uuid, username, current_streak, highest_streak, last_claim, grace_used, grace_week
                    FROM streaks WHERE uuid = ?
                    """)) {
                statement.setString(1, "11111111-2222-3333-4444-555555555555");
                try (ResultSet result = statement.executeQuery()) {
                    assertTrue(result.next());
                    assertEquals("OldName", result.getString("username"));
                    assertEquals(12, result.getInt("current_streak"));
                    assertEquals(25, result.getInt("highest_streak"));
                    assertEquals(1700000000L, result.getLong("last_claim"));
                    assertEquals(1, result.getInt("grace_used"));
                    assertEquals(42, result.getInt("grace_week"));
                }
            }

            assertFalse(hasIndex(connection, "idx_streaks_username_nocase"));
            assertTrue(hasIndex(connection, "idx_streaks_current_leaderboard"));
            assertTrue(hasIndex(connection, "idx_streaks_highest_leaderboard"));
            assertTrue(hasIdentityLinksTable(connection));
        }
    }

    @Test
    void linkedBedrockOnlyRowSeedsJavaAndKeepsItsOwnStreak() throws Exception {
        try (Connection connection = initializedDatabase()) {
            UUIDs ids = ids();
            insertStreak(connection, ids.bedrock(), " .Bedrock", 12, 30, 1_700_000_000L, 2, 42);

            assertTrue(merge(connection, ids));

            assertEquals(12, requireStreak(connection, ids.bedrock()).current);
            PlayerStreak migrated = requireStreak(connection, ids.java());
            assertEquals("JavaName", migrated.username);
            assertEquals(12, migrated.current);
            assertEquals(30, migrated.highest);
            assertEquals(1_700_000_000L, migrated.lastClaim);
            assertEquals(2, migrated.graceUsed);
            assertEquals(42, migrated.graceWeek);
            assertEquals(ids.java(), linkedJavaUuid(connection, ids.bedrock()));

            assertFalse(merge(connection, ids));
            assertEquals(2, streakCount(connection));
        }
    }

    @Test
    void linkedConflictUsesNewestClaimAndMaximumHighestStreak() throws Exception {
        try (Connection connection = initializedDatabase()) {
            UUIDs ids = ids();
            insertStreak(connection, ids.bedrock(), ".Bedrock", 18, 90, 2_000L, 3, 41);
            insertStreak(connection, ids.java(), "JavaName", 7, 55, 1_000L, 1, 42);

            merge(connection, ids);

            PlayerStreak merged = requireStreak(connection, ids.java());
            assertEquals(18, merged.current);
            assertEquals(90, merged.highest);
            assertEquals(2_000L, merged.lastClaim);
            assertEquals(3, merged.graceUsed);
            assertEquals(41, merged.graceWeek);
            assertEquals(18, requireStreak(connection, ids.bedrock()).current);
        }
    }

    @Test
    void javaRowWinsEqualClaimTimestamp() throws Exception {
        try (Connection connection = initializedDatabase()) {
            UUIDs ids = ids();
            insertStreak(connection, ids.bedrock(), ".Bedrock", 18, 90, 2_000L, 3, 41);
            insertStreak(connection, ids.java(), "JavaName", 7, 55, 2_000L, 1, 42);

            merge(connection, ids);

            PlayerStreak merged = requireStreak(connection, ids.java());
            assertEquals(7, merged.current);
            assertEquals(90, merged.highest);
            assertEquals(2_000L, merged.lastClaim);
            assertEquals(1, merged.graceUsed);
            assertEquals(42, merged.graceWeek);
        }
    }

    @Test
    void unlinkKeepsTheOriginalBedrockStreakAndTheLinkedProgressUnderJava() throws Exception {
        try (Connection connection = initializedDatabase()) {
            UUIDs ids = ids();
            insertStreak(connection, ids.bedrock(), ".Bedrock", 12, 30, 1_700_000_000L, 2, 42);
            merge(connection, ids);
            insertStreak(connection, ids.java(), "JavaName", 17, 30, 1_700_100_000L, 0, 42);

            assertTrue(LoginStreakManager.reconcileUnlinkedIdentity(connection, ids.bedrock()));

            PlayerStreak java = requireStreak(connection, ids.java());
            PlayerStreak bedrock = requireStreak(connection, ids.bedrock());
            assertEquals(17, java.current);
            assertEquals(12, bedrock.current);
            assertEquals(30, bedrock.highest);
            assertEquals(1_700_000_000L, bedrock.lastClaim);
            assertEquals(".Bedrock", bedrock.username);
            assertNull(linkedJavaUuid(connection, ids.bedrock()));

            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE streaks SET current_streak = 99 WHERE uuid = ?")) {
                statement.setString(1, ids.bedrock().toString());
                statement.executeUpdate();
            }
            assertEquals(17, requireStreak(connection, ids.java()).current);
            assertEquals(99, requireStreak(connection, ids.bedrock()).current);
        }
    }

    private boolean merge(Connection connection, UUIDs ids) throws Exception {
        return LoginStreakManager.reconcileLinkedIdentity(connection, ids.bedrock(), ids.java(), "JavaName",
                LoginStreakManager.StreakLinkingType.MERGE, streak -> streak.current, 1_800_000_000L, 86_400L);
    }

    private boolean hasIndex(Connection connection, String indexName) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ?")) {
            statement.setString(1, indexName);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private boolean hasIdentityLinksTable(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'streak_identity_links'")) {
            return result.next();
        }
    }

    private Connection initializedDatabase() throws Exception {
        Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:");
        LoginStreakManager.initializeSchema(connection);
        return connection;
    }

    private void insertStreak(Connection connection, java.util.UUID uuid, String username,
                              int current, int highest, long lastClaim, int graceUsed, int graceWeek) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT OR REPLACE INTO streaks
                (uuid, username, current_streak, highest_streak, last_claim, grace_used, grace_week)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            statement.setString(1, uuid.toString());
            statement.setString(2, username);
            statement.setInt(3, current);
            statement.setInt(4, highest);
            statement.setLong(5, lastClaim);
            statement.setInt(6, graceUsed);
            statement.setInt(7, graceWeek);
            statement.executeUpdate();
        }
    }

    private PlayerStreak requireStreak(Connection connection, java.util.UUID uuid) throws Exception {
        PlayerStreak streak = readStreak(connection, uuid);
        assertNotNull(streak, () -> "Missing streak row for " + uuid);
        return streak;
    }

    private PlayerStreak readStreak(Connection connection, java.util.UUID uuid) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("SELECT * FROM streaks WHERE uuid = ?")) {
            statement.setString(1, uuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? new PlayerStreak(uuid, result.getString("username"),
                        result.getInt("current_streak"), result.getInt("highest_streak"),
                        result.getLong("last_claim"), result.getInt("grace_used"),
                        result.getInt("grace_week")) : null;
            }
        }
    }

    private java.util.UUID linkedJavaUuid(Connection connection, java.util.UUID bedrockUuid) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT java_uuid FROM streak_identity_links WHERE bedrock_uuid = ?")) {
            statement.setString(1, bedrockUuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? java.util.UUID.fromString(result.getString(1)) : null;
            }
        }
    }

    private int streakCount(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM streaks")) {
            return result.next() ? result.getInt(1) : 0;
        }
    }

    private UUIDs ids() {
        return new UUIDs(java.util.UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
                java.util.UUID.fromString("11111111-2222-3333-4444-555555555555"));
    }

    private record UUIDs(java.util.UUID bedrock, java.util.UUID java) {
    }
}