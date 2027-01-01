package dev.shoam.streaks;

import dev.shoam.streaks.StreakTargetResolver.BedrockIdentityResolver;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.geysermc.floodgate.api.FloodgateApi;
import org.geysermc.floodgate.api.link.PlayerLink;
import org.geysermc.floodgate.api.player.FloodgatePlayer;
import org.geysermc.floodgate.util.LinkedPlayer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FloodgateIdentityResolverTest {

    private static final UUID BEDROCK_UUID = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
    private static final UUID JAVA_UUID = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @Test
    void resolvesPrefixedOfflineGamertagsToTheLinkedJavaIdentity() {
        AtomicReference<String> requestedGamertag = new AtomicReference<>();
        FloodgateIdentityResolver resolver = resolver(".", List.of(),
                (name, bedrockId) -> LinkedPlayer.of("JavaName", JAVA_UUID, bedrockId), requestedGamertag);

        BedrockIdentityResolver.Identity result = resolver.resolveOffline(".BedrockName").join();

        assertEquals("BedrockName", requestedGamertag.get());
        assertEquals(new BedrockIdentityResolver.Identity(JAVA_UUID, "JavaName", BEDROCK_UUID, ".BedrockName"), result);
    }

    @Test
    void resolvesUnlinkedOfflineGamertagsToTheFloodgateUuid() {
        AtomicReference<String> requestedGamertag = new AtomicReference<>();
        FloodgateIdentityResolver resolver = resolver(".", List.of(),
                (name, bedrockId) -> null, requestedGamertag);

        BedrockIdentityResolver.Identity result = resolver.resolveOffline("BedrockName").join();

        assertEquals("BedrockName", requestedGamertag.get());
        assertEquals(new BedrockIdentityResolver.Identity(BEDROCK_UUID, ".BedrockName",
                BEDROCK_UUID, ".BedrockName", true), result);
    }

    @Test
    void resolvesRecognizedBedrockUuidToLinkedJavaIdentity() {
        FloodgateIdentityResolver resolver = resolver(".", List.of(),
                (name, bedrockId) -> LinkedPlayer.of("JavaName", JAVA_UUID, bedrockId), new AtomicReference<>());

        assertEquals(new BedrockIdentityResolver.Identity(JAVA_UUID, "JavaName", BEDROCK_UUID, null),
                resolver.resolveUuid(BEDROCK_UUID).join());
    }

    @Test
    void disabledLinkingResolvesOfflineNamesAndUuidsWithoutQueryingLinks() {
        FloodgateIdentityResolver resolver = resolver(".", List.of(), null, new AtomicReference<>());

        assertEquals(new BedrockIdentityResolver.Identity(BEDROCK_UUID, ".BedrockName",
                BEDROCK_UUID, ".BedrockName"), resolver.resolveOffline(".BedrockName").join());
        assertEquals(new BedrockIdentityResolver.Identity(BEDROCK_UUID, null, BEDROCK_UUID, null),
                resolver.resolveUuid(BEDROCK_UUID).join());
    }

    @ParameterizedTest
    @CsvSource({"., ABCDEFGHIJKLMNOP, .ABCDEFGHIJKLMNO", "., .ABCDEFGHIJKLMNOP, .ABCDEFGHIJKLMNO",
            "BR_, BR_ABCDEFGHIJKLMNOP, BR_ABCDEFGHIJKLM", "'', ABCDEFGHIJKLMNOP, ABCDEFGHIJKLMNOP"})
    void offlineNamesRespectFloodgatesLengthLimit(String prefix, String input, String serverName) {
        AtomicReference<String> requestedGamertag = new AtomicReference<>();
        for (boolean linked : List.of(false, true)) {
            FloodgateIdentityResolver resolver = resolver(prefix, List.of(), (name, id) ->
                    linked ? LinkedPlayer.of("JavaName", JAVA_UUID, id) : null, requestedGamertag);

            BedrockIdentityResolver.Identity result = resolver.resolveOffline(input).join();

            assertEquals("ABCDEFGHIJKLMNOP", requestedGamertag.get());
            assertEquals(new BedrockIdentityResolver.Identity(linked ? JAVA_UUID : BEDROCK_UUID,
                    linked ? "JavaName" : serverName, BEDROCK_UUID, serverName, !linked), result);
        }
    }

    @ParameterizedTest
    @CsvSource({"., .Bedrock_Name, .Bedrock_Name", "., Bedrock_Name, .Bedrock_Name",
            "BR_, BR_Bedrock_Name, BR_Bedrock_Name", "BR_, br_Bedrock_Name, BR_Bedrock_Name",
            "'', Bedrock_Name, Bedrock_Name",
            "., '.Bedrock Name', '.Bedrock Name'"})
    void offlineSpaceReplacementUsesRawGamertagAndPreservesServerName(String prefix, String input, String serverName) {
        AtomicReference<String> requestedGamertag = new AtomicReference<>();
        for (boolean linked : List.of(false, true)) {
            FloodgateIdentityResolver resolver = resolver(prefix, List.of(), (name, id) ->
                    linked ? LinkedPlayer.of("JavaName", JAVA_UUID, id) : null, requestedGamertag);

            BedrockIdentityResolver.Identity result = resolver.resolveOffline(input).join();

            assertEquals("Bedrock Name", requestedGamertag.get());
            assertEquals(new BedrockIdentityResolver.Identity(linked ? JAVA_UUID : BEDROCK_UUID,
                    linked ? "JavaName" : serverName, BEDROCK_UUID, serverName, !linked), result);
        }
    }

    @ParameterizedTest
    @CsvSource({".Bedrock_Name,.Bedrock_Name", ",.Bedrock_Name", ".New_Name,.New_Name"})
    void offlineGamertagUsesTheServerOrSavedName(String cachedName, String expected, @TempDir Path directory) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            db.insert(BEDROCK_UUID, ".Bedrock_Name", 8, 8, db.clock.instant().getEpochSecond(), 0, 1);
            var requestedGamertag = new AtomicReference<String>();
            var resolver = resolver(".", List.of(), null, requestedGamertag);
            var mainTasks = new java.util.ArrayDeque<Runnable>();
            var server = proxy(Server.class, (method, args) -> switch (method) {
                case "getOnlinePlayers" -> List.of();
                case "getOfflinePlayer" -> {
                    assertEquals(BEDROCK_UUID, args[0]);
                    yield proxy(OfflinePlayer.class, (offlineMethod, ignored) -> {
                        assertEquals("getName", offlineMethod);
                        return cachedName;
                    });
                }
                default -> throw new AssertionError(method);
            });

            var future = StreakTargetResolver.resolve(server, db.manager, resolver,
                    "Bedrock Name", true, mainTasks::add);
            mainTasks.remove().run();
            var target = future.join();
            assertEquals("Bedrock Name", requestedGamertag.get());
            assertEquals(expected, target.name());
            assertEquals(expected, db.manager.findStreakByUuidAsync(BEDROCK_UUID).join().username);
        }
    }

    @ParameterizedTest
    @CsvSource({"., .ABCDEFGHIJKLMNO, .ABCDEFGHIJKLMNO, bedrock", "BR_, br_ABCDEFGHIJKLM, BR_ABCDEFGHIJKLM, bedrock",
            "., .ABCDEFGHIJKLMNO, .ABCDEFGHIJKLMNO, java", "BR_, br_ABCDEFGHIJKLM, BR_ABCDEFGHIJKLM, java",
            "., .ABCDEFGHIJKLMNO, .ABCDEFGHIJKLMNO, none", "BR_, br_ABCDEFGHIJKLM, BR_ABCDEFGHIJKLM, none"})
    void shortenedOfflineNamesRequireACachedBedrockUuid(String prefix, String input, String serverName,
                                                        String cache, @TempDir Path directory) throws Exception {
        for (boolean linked : List.of(false, true)) {
            try (var db = new StreakTestDatabase(directory, null)) {
                db.insert(BEDROCK_UUID, serverName, 9, 9, db.clock.instant().getEpochSecond(), 0, 1);
                if (linked) db.insert(JAVA_UUID, "JavaName", 12, 12, db.clock.instant().getEpochSecond(), 0, 1);
                AtomicReference<String> requestedGamertag = new AtomicReference<>();
                FloodgateIdentityResolver resolver = resolver(prefix, List.of(), (name, id) ->
                        linked ? LinkedPlayer.of("JavaName", JAVA_UUID, id) : null, requestedGamertag);
                OfflinePlayer cached = proxy(OfflinePlayer.class, (method, args) -> switch (method) {
                    case "getUniqueId" -> cache.equals("java") ? JAVA_UUID : BEDROCK_UUID;
                    case "getName" -> serverName;
                    default -> throw new AssertionError(method);
                });
                var javaPlayer = db.onlinePlayer(JAVA_UUID, "JavaName", "shamplugin.graces.5");
                Server server = proxy(Server.class, (method, args) -> switch (method) {
                    case "getOnlinePlayers" -> List.of();
                    case "getPlayer" -> { assertEquals(JAVA_UUID, args[0]); yield javaPlayer; }
                    case "getOfflinePlayerIfCached" -> { assertEquals(input, args[0]); yield cache.equals("none") ? null : cached; }
                    default -> throw new AssertionError(method);
                });

                var target = StreakTargetResolver.resolve(server, db.manager, resolver, input, true, Runnable::run).join();

                if (cache.equals("bedrock")) {
                    assertTrue(target.found());
                    assertEquals(linked ? JAVA_UUID : BEDROCK_UUID, target.uuid());
                    if (linked) assertEquals(5, db.manager.getMaxGracePerCycle(target.player()));
                    assertEquals(linked ? "JavaName" : serverName, target.name());
                    assertEquals(serverName, target.bedrockUsername());
                    assertEquals(linked ? 12 : 9, target.streak().current);
                } else {
                    assertEquals(StreakTargetResolver.Failure.FULL_BEDROCK_NAME_REQUIRED, target.failure());
                    assertEquals(9, db.manager.findStreakByUuidAsync(BEDROCK_UUID).join().current);
                }
                assertNull(requestedGamertag.get(), "The abbreviated name must never reach Xbox lookup");
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"reset,25", "bedrock,25", "highest,0"})
    void missingOfflineLinkCannotReplayTransfer(String policy, int current, @TempDir Path directory) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            db.config.set(LoginStreakManager.STREAK_LINKING_TYPE_SETTING, policy);
            db.manager.setStreakAsync(BEDROCK_UUID, ".Alex", 3, true).join();
            db.manager.findStreakByUuidAsync(JAVA_UUID, "JavaName", BEDROCK_UUID).join();
            db.manager.setStreakAsync(JAVA_UUID, "JavaName", 25, true).join();
            if (current == 0) db.manager.setStreakAsync(JAVA_UUID, "JavaName", 0, true).join();
            var link = new AtomicReference<LinkedPlayer>();
            var resolver = resolver(".", List.of(), (name, id) -> link.get(), new AtomicReference<>());
            var server = proxy(Server.class, (method, args) -> switch (method) {
                case "getOnlinePlayers" -> List.of();
                case "getPlayer" -> null;
                case "getOfflinePlayer" -> proxy(OfflinePlayer.class, (m, a) -> null);
                default -> throw new AssertionError(method);
            });
            for (String input : List.of(BEDROCK_UUID.toString(), ".Alex")) {
                for (boolean reading : List.of(true, false)) {
                    var error = assertThrows(java.util.concurrent.CompletionException.class, () ->
                            StreakTargetResolver.resolve(server, db.manager, resolver, input, reading, Runnable::run).join());
                    assertTrue(error.getMessage().contains("Keeping the link"));
                }
            }
            link.set(LinkedPlayer.of("JavaName", JAVA_UUID, BEDROCK_UUID));
            var restored = StreakTargetResolver.resolve(server, db.manager, resolver,
                    BEDROCK_UUID.toString(), true, Runnable::run).join();
            assertEquals(JAVA_UUID, restored.uuid());
            assertEquals(current, restored.streak().current);
            assertEquals(25, restored.streak().highest);

            // An online unlinked session is authoritative and restores the original Bedrock row.
            var online = resolver(".", List.of(floodgatePlayer("Alex", ".Alex", ".Alex", BEDROCK_UUID)),
                    (name, id) -> null, new AtomicReference<>());
            assertEquals(3, StreakTargetResolver.resolve(server, db.manager, online,
                    BEDROCK_UUID.toString(), true, Runnable::run).join().streak().current);
            assertEquals(2, db.manager.getTopHighestAsync(10).join().size());
        }
    }

    @Test
    void exactOnlineNamesWinOverRawGamertagDuringClaims(@TempDir Path directory) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var javaPlayer = db.onlinePlayer(JAVA_UUID, "Alex");
            var bedrockPlayer = db.onlinePlayer(BEDROCK_UUID, ".Alex");
            var resolver = resolver(".", List.of(floodgatePlayer("Alex", ".Alex", ".Alex", BEDROCK_UUID)),
                    (name, id) -> null, new AtomicReference<>());
            var server = proxy(Server.class, (method, args) -> switch (method) {
                case "getOnlinePlayers" -> db.onlinePlayers;
                case "getPlayer" -> JAVA_UUID.equals(args[0]) ? javaPlayer : bedrockPlayer;
                default -> throw new AssertionError(method);
            });
            for (var player : db.onlinePlayers) {
                var target = StreakTargetResolver.resolve(server, db.manager, resolver,
                        player.getName(), false, Runnable::run).join();
                assertEquals(player.getUniqueId(), target.uuid());
                assertEquals(player == javaPlayer ? null : BEDROCK_UUID, target.bedrockUuid());
                db.manager.processClaimAsync(target.uuid(), target.name(), true, target.player(), target.bedrockUuid()).join();
            }
            assertEquals(1, db.manager.findStreakByUuidAsync(JAVA_UUID).join().current);
            assertEquals(1, db.manager.findStreakByUuidAsync(BEDROCK_UUID).join().current);
        }
    }

    @Test
    void onlineSpacedGamertagKeepsFloodgatesServerNameForReconciliation() {
        FloodgatePlayer player = floodgatePlayer("Bedrock Name", ".Bedrock_Name", "JavaName", JAVA_UUID);
        FloodgateIdentityResolver resolver = resolver(".", List.of(player),
                (name, id) -> null, new AtomicReference<>());

        assertEquals(new BedrockIdentityResolver.Identity(JAVA_UUID, "JavaName", BEDROCK_UUID, ".Bedrock_Name"),
                resolver.findOnlineMatches(".Bedrock_Name").getFirst());
    }

    @Test
    void onlineLookupAcceptsRawAndPrefixedFloodgateNamesAndUsesTheEffectiveUuid() {
        FloodgatePlayer player = floodgatePlayer("BedrockName", ".BedrockName", "JavaName", JAVA_UUID);
        FloodgateIdentityResolver resolver = resolver(".", List.of(player),
                (name, bedrockId) -> null, new AtomicReference<>());

        assertTrue(resolver.hasUsernamePrefix(".BedrockName"));
        assertEquals(List.of(new BedrockIdentityResolver.Identity(JAVA_UUID, "JavaName", BEDROCK_UUID, ".BedrockName")),
                resolver.findOnlineMatches("BedrockName"));
        assertEquals(List.of(new BedrockIdentityResolver.Identity(JAVA_UUID, "JavaName", BEDROCK_UUID, ".BedrockName")),
                resolver.findOnlineMatches("bedrockname"));
        assertEquals(List.of(new BedrockIdentityResolver.Identity(JAVA_UUID, "JavaName", BEDROCK_UUID, ".BedrockName")),
                resolver.findOnlineMatches(".BedrockName"));
        BedrockIdentityResolver.Identity linkedIdentity =
                new BedrockIdentityResolver.Identity(JAVA_UUID, "JavaName", BEDROCK_UUID, ".BedrockName");
        assertEquals(linkedIdentity, resolver.findOnlineIdentity(JAVA_UUID));
        assertEquals(linkedIdentity, resolver.findOnlineIdentity(BEDROCK_UUID));
    }

    @Test
    void onlineUnlinkedPlayerUsesFloodgatesEffectiveServerIdentity() {
        FloodgatePlayer player = floodgatePlayer("BedrockName", ".BedrockName", ".BedrockName", BEDROCK_UUID);
        FloodgateIdentityResolver resolver = resolver(".", List.of(player),
                (name, bedrockId) -> null, new AtomicReference<>());

        assertEquals(List.of(new BedrockIdentityResolver.Identity(BEDROCK_UUID, ".BedrockName",
                        BEDROCK_UUID, ".BedrockName")),
                resolver.findOnlineMatches("BedrockName"));
    }

    private FloodgateIdentityResolver resolver(String prefix,
                                               Collection<FloodgatePlayer> players,
                                               BiFunction<String, UUID, LinkedPlayer> linkedPlayer,
                                               AtomicReference<String> requestedGamertag) {
        PlayerLink playerLink = proxy(PlayerLink.class, (method, args) -> switch (method) {
            case "isEnabled" -> linkedPlayer != null;
            case "getLinkedPlayer" -> linkedPlayer == null
                    ? CompletableFuture.failedFuture(new IllegalStateException("Account linking is disabled"))
                    : CompletableFuture.completedFuture(linkedPlayer.apply("BedrockName", (UUID) args[0]));
            default -> null;
        });
        FloodgateApi api = proxy(FloodgateApi.class, (method, args) -> switch (method) {
            case "getPlayerPrefix" -> prefix;
            case "getPlayers" -> players;
            case "isFloodgateId" -> BEDROCK_UUID.equals(args[0]);
            case "getUuidFor" -> {
                requestedGamertag.set((String) args[0]);
                yield CompletableFuture.completedFuture(BEDROCK_UUID);
            }
            case "getPlayerLink" -> playerLink;
            default -> null;
        });
        return new FloodgateIdentityResolver(api);
    }

    private FloodgatePlayer floodgatePlayer(String username,
                                            String javaUsername,
                                            String correctUsername,
                                            UUID correctUuid) {
        return proxy(FloodgatePlayer.class, (method, args) -> switch (method) {
            case "getUsername" -> username;
            case "getJavaUsername" -> javaUsername;
            case "getCorrectUsername" -> correctUsername;
            case "getCorrectUniqueId" -> correctUuid;
            case "getJavaUniqueId" -> BEDROCK_UUID;
            default -> null;
        });
    }

    @SuppressWarnings("unchecked")
    private <T> T proxy(Class<T> type, BiFunction<String, Object[], Object> handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> handler.apply(method.getName(), args));
    }
}
