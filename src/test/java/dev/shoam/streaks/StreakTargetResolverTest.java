package dev.shoam.streaks;

import dev.shoam.streaks.StreakTargetResolver.BedrockIdentityResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import com.destroystokyo.paper.profile.PlayerProfile;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreakTargetResolverTest {

    @TempDir Path directory;

    @ParameterizedTest
    @CsvSource({"Alex,true,false,true,false", ".Alex,true,false,false,false",
            "Alex,false,false,true,false", "Alex,true,true,false,false", "Alex,true,false,false,true"})
    void onlineMatchesCheckOfflineJavaCollisions(String input, boolean playedBefore, boolean linked,
                                                boolean ambiguous, boolean javaOnline) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            long now = db.clock.instant().getEpochSecond();
            UUID java = db.insert("Alex", 12, now);
            UUID bedrock = db.insert(".Alex", 3, now);
            UUID effective = linked || javaOnline ? java : bedrock;
            String username = linked || javaOnline ? "Alex" : ".Alex";
            Player player = proxy(Player.class, (method, args) -> switch (method) {
                case "getUniqueId" -> effective;
                case "getName" -> username;
                default -> throw new AssertionError(method);
            });
            var lookups = new AtomicInteger();
            Server server = proxy(Server.class, (method, args) -> switch (method) {
                case "getOnlinePlayers" -> List.of(player);
                case "getPlayer" -> player;
                case "getOfflinePlayerIfCached" -> null;
                case "createProfile" -> {
                    lookups.incrementAndGet();
                    yield proxy(PlayerProfile.class, (m, a) -> CompletableFuture.completedFuture(
                            proxy(PlayerProfile.class, (getter, ignored) -> getter.equals("getId") ? java : "Alex")));
                }
                case "getOfflinePlayer" -> offline(java, "Alex", playedBefore);
                default -> throw new AssertionError(method);
            });
            BedrockIdentityResolver resolver = proxy(BedrockIdentityResolver.class, (method, args) -> switch (method) {
                case "hasUsernamePrefix" -> input.startsWith(".");
                case "findOnlineMatches" -> javaOnline ? List.of() : List.of(
                        new BedrockIdentityResolver.Identity(effective, username, bedrock, ".Alex"));
                default -> throw new AssertionError("Unexpected Floodgate lookup: " + method);
            });
            var target = StreakTargetResolver.resolve(server, db.manager, resolver, input, true, Runnable::run).join();
            assertEquals(input.startsWith(".") || javaOnline || linked ? 0 : 1, lookups.get());
            if (ambiguous) {
                assertEquals(StreakTargetResolver.Failure.AMBIGUOUS_IDENTITY, target.failure());
                assertEquals(12, db.manager.findStreakByUuidAsync(java).join().current);
                assertEquals("Alex", db.manager.findStreakByUuidAsync(java).join().username);
                assertEquals(3, db.manager.findStreakByUuidAsync(bedrock).join().current);
                assertEquals(".Alex", db.manager.findStreakByUuidAsync(bedrock).join().username);
            } else {
                assertTrue(target.found());
                assertEquals(effective, target.uuid());
                assertSame(player, target.player());
                assertEquals(javaOnline ? null : bedrock, target.bedrockUuid());
                assertEquals(javaOnline ? null : ".Alex", target.bedrockUsername());
            }
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void unknownBedrockNameIsRejectedBeforeDatabaseReconciliation(String name) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            long now = db.clock.instant().getEpochSecond();
            UUID java = db.insert("JavaName", 12, now);
            UUID bedrock = UUID.randomUUID();
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            db.manager.findStreakByUuidAsync(java, "JavaName", bedrock).join();
            var candidate = new StreakTargetResolver.Candidate(bedrock, name, bedrock, null);
            for (boolean saved : List.of(false, true)) {
                if (saved) db.insert(bedrock, name, 3, 9, now, 1, 2967);
                var target = StreakTargetResolver.resolveCandidate(db.manager, candidate, null, bedrock.toString(), false).join();
                assertFalse(target.found());
                assertEquals(StreakTargetResolver.Failure.IDENTITY_NAME_MISSING, target.failure());
                assertTrue(StreakTargetResolver.failureMessage(target).contains("Floodgate-prefixed"));
                assertEquals(12, db.manager.findStreakByUuidAsync(java).join().current);
                assertEquals("JavaName", db.manager.findStreakByUuidAsync(java).join().username);
                if (!saved) assertNull(db.manager.findStreakByUuidAsync(bedrock).join());
            }
            try (var statement = db.writer.createStatement();
                 var result = statement.executeQuery("SELECT java_uuid FROM streak_identity_links")) {
                assertTrue(result.next());
                assertEquals(java.toString(), result.getString(1));
            }
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void bedrockUuidRecoversItsOwnSavedName(String name) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            UUID bedrock = UUID.randomUUID();
            long now = db.clock.instant().getEpochSecond();
            db.insert(bedrock, ".Alex", 3, 9, now, 1, 2967);
            Server server = proxy(Server.class, (method, args) -> switch (method) {
                case "getPlayer" -> null;
                case "getOfflinePlayer" -> offline(bedrock, null, false);
                default -> throw new AssertionError(method);
            });
            BedrockIdentityResolver resolver = proxy(BedrockIdentityResolver.class, (method, args) -> switch (method) {
                case "findOnlineIdentity" -> null;
                case "resolveUuid" -> CompletableFuture.completedFuture(
                        new BedrockIdentityResolver.Identity(bedrock, name, bedrock, null));
                default -> throw new AssertionError(method);
            });
            for (boolean requireExisting : List.of(false, true)) {
                var target = StreakTargetResolver.resolve(server, db.manager, resolver,
                        bedrock.toString(), requireExisting, Runnable::run).join();
                assertTrue(target.found());
                assertEquals(bedrock, target.uuid());
                assertEquals(".Alex", target.name());
                assertEquals(".Alex", target.bedrockUsername());
                assertEquals(3, target.streak().current);
                assertEquals(9, target.streak().highest);
                assertEquals(now, target.streak().lastClaim);
                assertEquals(1, target.streak().graceUsed);
                assertEquals(2967, target.streak().graceWeek);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void uncachedProfileCompletesWithoutBlockingAndChecksPlayerOnMainExecutor(boolean playedBefore) throws Exception {
        UUID uuid = UUID.randomUUID();
        var lookup = new CompletableFuture<PlayerProfile>();
        var mainTasks = new ArrayDeque<Runnable>();
        OfflinePlayer offline = offline(uuid, "OldName", playedBefore);
        PlayerProfile updated = proxy(PlayerProfile.class, (method, args) -> switch (method) {
            case "getId" -> uuid;
            case "getName" -> "NewName";
            default -> null;
        });
        PlayerProfile profile = proxy(PlayerProfile.class, (method, args) -> lookup);
        Server server = proxy(Server.class, (method, args) -> switch (method) {
            case "createProfile" -> profile;
            case "getOfflinePlayer" -> {
                assertEquals(uuid, args[0]); // No blocking String overload.
                yield offline;
            }
            default -> null;
        });

        var result = StreakTargetResolver.resolveJavaProfile(server, "newname", null, mainTasks::add);
        assertFalse(result.isDone());
        assertTrue(mainTasks.isEmpty());
        lookup.complete(updated);
        assertFalse(result.isDone());
        mainTasks.remove().run();
        assertEquals(playedBefore ? new StreakTargetResolver.Candidate(uuid, "NewName") : null, result.join());
        if (!playedBefore) {
            try (var db = new StreakTestDatabase(directory, null)) {
                assertNull(StreakTargetResolver.resolveJavaProfile(server, "newname", db.manager, Runnable::run).join());
                db.insert(uuid, "OldName", 4, 6, db.clock.instant().getEpochSecond(), 0, 2967);
                // A previous read-only miss does not cache a missing row.
                assertEquals(new StreakTargetResolver.Candidate(uuid, "NewName"),
                        StreakTargetResolver.resolveJavaProfile(server, "newname", db.manager, Runnable::run).join());
            }
        }
    }

    @Test
    void cachedJavaNameMustStillBelongToTheSameAccount() {
        UUID uuid = UUID.randomUUID();
        String body = "{\"name\":\"Alex\",\"id\":\"" + uuid.toString().replace("-", "") + "\"}";
        assertEquals("Alex", StreakTargetResolver.verifiedName("alex", uuid, 200, body));
        assertThrows(IllegalStateException.class, () -> StreakTargetResolver.verifiedName("Alex", UUID.randomUUID(), 200, body));
        assertThrows(IllegalStateException.class, () -> StreakTargetResolver.verifiedName("OldName", uuid, 200, body));
        assertThrows(IllegalStateException.class, () -> StreakTargetResolver.verifiedName("Alex", uuid, 429, ""));
    }

    @Test
    void failedAndIncompleteProfilesDoNotProduceTargets() {
        var lookup = new CompletableFuture<PlayerProfile>();
        PlayerProfile profile = proxy(PlayerProfile.class, (method, args) -> lookup);
        Server server = proxy(Server.class, (method, args) -> {
            if (method.equals("getOfflinePlayerIfCached")) return null;
            assertEquals("createProfile", method);
            return profile;
        });
        var failed = StreakTargetResolver.resolveJavaProfile(server, "Unknown", null, Runnable::run);
        lookup.completeExceptionally(new IllegalStateException("profile service unavailable"));
        assertThrows(CompletionException.class, failed::join);
        var incomplete = CompletableFuture.completedFuture(proxy(PlayerProfile.class, (method, args) -> null));
        PlayerProfile empty = proxy(PlayerProfile.class, (method, args) -> incomplete);
        Server missing = proxy(Server.class, (method, args) -> method.equals("createProfile") ? empty : null);
        assertNull(StreakTargetResolver.resolveJavaProfile(missing, "Unknown", null, Runnable::run).join());
    }

    private OfflinePlayer offline(UUID uuid, String name, boolean playedBefore) {
        return proxy(OfflinePlayer.class, (method, args) -> switch (method) {
            case "getUniqueId" -> uuid;
            case "getName" -> name;
            case "isOnline" -> false;
            case "hasPlayedBefore" -> playedBefore;
            default -> null;
        });
    }

    @SuppressWarnings("unchecked")
    private <T> T proxy(Class<T> type, BiFunction<String, Object[], Object> handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> handler.apply(method.getName(), args));
    }

    @Test
    void acceptsCanonicalUuidTargets() {
        UUID uuid = UUID.randomUUID();

        assertEquals(uuid, StreakTargetResolver.parseUuid(uuid.toString()));
        assertNull(StreakTargetResolver.parseUuid("not-a-uuid"));
        assertNull(StreakTargetResolver.parseUuid(uuid.toString().replace("-", "")));
    }

    @Test
    void selectsTheOnlyAvailableOfflineIdentity() {
        StreakTargetResolver.Candidate java = candidate("11111111-2222-3333-4444-555555555555", "JavaName");
        StreakTargetResolver.Candidate bedrock = candidate("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", ".BedrockName");

        assertEquals(java, StreakTargetResolver.selectOfflineIdentity(java, null, null, false).candidate());
        assertEquals(bedrock, StreakTargetResolver.selectOfflineIdentity(null, bedrock, null, false).candidate());
    }

    @Test
    void rejectsDifferentJavaAndBedrockUuidCandidates() {
        StreakTargetResolver.Candidate java = candidate("11111111-2222-3333-4444-555555555555", "Alex");
        StreakTargetResolver.Candidate bedrock = candidate("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", ".Alex");

        assertEquals(StreakTargetResolver.Failure.AMBIGUOUS_IDENTITY,
                StreakTargetResolver.selectOfflineIdentity(java, bedrock, null, false).failure());
    }

    @Test
    void prefersFloodgateCandidateWhenTheConfiguredPrefixWasExplicit() {
        StreakTargetResolver.Candidate bedrock = candidate("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", ".Alex");

        StreakTargetResolver.IdentityResolution result = StreakTargetResolver.selectOfflineIdentity(null, bedrock, null, true);

        assertEquals(bedrock, result.candidate());
        assertNull(result.failure());
        assertEquals(StreakTargetResolver.Failure.IDENTITY_LOOKUP_FAILED,
                StreakTargetResolver.selectOfflineIdentity(null, null, new CompletionException(new IllegalStateException("offline")), true).failure());
    }

    @Test
    void fallsBackToJavaWhenFloodgateLookupFailsForAnUnprefixedKnownProfile() {
        StreakTargetResolver.Candidate java = candidate("11111111-2222-3333-4444-555555555555", "Alex");

        assertEquals(java, StreakTargetResolver.selectOfflineIdentity(
                java, null, new CompletionException(new IllegalStateException("offline")), false).candidate());
    }

    private StreakTargetResolver.Candidate candidate(String uuid, String username) {
        return new StreakTargetResolver.Candidate(UUID.fromString(uuid), username);
    }
}
