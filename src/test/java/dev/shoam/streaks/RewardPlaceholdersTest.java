package dev.shoam.streaks;

import com.destroystokyo.paper.profile.PlayerProfile;
import dev.shoam.Manager;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.shoam.PluginTestSupport.allocate;
import static dev.shoam.PluginTestSupport.proxy;
import static dev.shoam.PluginTestSupport.set;
import static org.junit.jupiter.api.Assertions.*;

class RewardPlaceholdersTest {
    @TempDir Path directory;

    @Test
    void disabledToggleAndMissingPlaceholderApiNeverLoadTheExpansion() throws Exception {
        var optionalLoads = new AtomicInteger();
        var dependencyChecks = new AtomicInteger();
        try (var loader = new URLClassLoader(new java.net.URL[]{Manager.class.getProtectionDomain().getCodeSource().getLocation()},
                getClass().getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("me.clip.placeholderapi.") || name.equals(RewardPlaceholders.class.getName())) {
                    optionalLoads.incrementAndGet();
                    throw new ClassNotFoundException(name);
                }
                if (name.equals(Manager.class.getName())) {
                    Class<?> loaded = findLoadedClass(name);
                    return loaded == null ? findClass(name) : loaded;
                }
                return super.loadClass(name, resolve);
            }
        }) {
            var config = new YamlConfiguration();
            JavaPlugin plugin = plugin(config, loader.loadClass(Manager.class.getName()).asSubclass(JavaPlugin.class));
            PluginManager plugins = proxy(PluginManager.class, (method, args) -> {
                        assertEquals("isPluginEnabled", method.getName());
                        assertEquals("PlaceholderAPI", args[0]);
                        dependencyChecks.incrementAndGet();
                        return false;
                    });
            set(plugin, "server", proxy(Server.class, (method, args) -> {
                assertEquals("getPluginManager", method.getName());
                return plugins;
            }));
            var register = plugin.getClass().getDeclaredMethod("registerRewardPlaceholders", RewardCommand.class);
            register.setAccessible(true);
            var rewards = new RewardCommand(plugin, null);
            assertDoesNotThrow(() -> register.invoke(plugin, rewards)); // Toggle defaults to false.
            config.set("axrewards.login-streaks.reward-placeholders-enabled", true);
            assertDoesNotThrow(() -> register.invoke(plugin, rewards)); // PAPI is absent.
            assertDoesNotThrow(() -> register.invoke(plugin, new Object[]{null})); // Streaks are unavailable.
            assertEquals(1, dependencyChecks.get());
            assertEquals(0, optionalLoads.get(), "Skipped registration must never attempt to load PlaceholderAPI");
        }
    }

    @Test
    void numericRewardsForPendingDoNotShadowExplicitPagination() throws Exception {
        var config = new YamlConfiguration();
        config.set("axrewards.login-streaks.rewards.2.streak", true);
        var rewards = new RewardCommand(plugin(config), null);
        assertEquals(1, rewards.pendingPage("pending"));
        assertEquals(0, rewards.pendingPage("Pending", "2"));
        assertEquals(2, rewards.pendingPage("pending", "--page=2"));
        assertEquals(3, rewards.pendingPage("pending", "3"));
    }

    @Test
    void exportsConfiguredStringsAtRewardThresholdsWithoutInspectingCommands() throws Exception {
        var config = new YamlConfiguration();
        String daily = "axrewards.login-streaks.rewards.daily";
        config.set(daily + ".placeholder-value", "2");
        config.set(daily + ".bonuses.3.placeholder-value", "5");
        config.set(daily + ".bonuses.7.placeholder-value", "15");
        config.set(daily + ".bonuses.7.commands", java.util.List.of("give %player% diamond 999"));
        config.set(daily + ".bonuses.bad.placeholder-value", "bad");
        config.set(daily + ".bonuses.14.commands", java.util.List.of("arbitrary command"));
        var rewards = new RewardCommand(plugin(config), null);
        assertEquals("2", rewards.getPlaceholderValue("daily", 0));
        assertEquals("2", rewards.getPlaceholderValue("daily", 2));
        assertEquals("5", rewards.getPlaceholderValue("DAILY", 3));
        assertEquals("5", rewards.getPlaceholderValue("daily", 6));
        assertEquals("15", rewards.getPlaceholderValue("daily", 7));
        assertEquals("15", rewards.getPlaceholderValue("daily", 13));
        assertEquals("2", rewards.getPlaceholderValue("daily", 14));
        assertNull(rewards.getPlaceholderValue("unknown", 7));
        config.set(daily + ".bonuses.7.placeholder-value", "VIP key + 1.5 coins");
        assertEquals("VIP key + 1.5 coins", rewards.getPlaceholderValue("daily", 7));
        config.set("login_streaks.rewards.weekly.bonuses.7.placeholder-value", "50");
        assertEquals("50", rewards.getPlaceholderValue("weekly", 7));
        assertEquals("0", rewards.getPlaceholderValue("weekly", 0));
    }

    @Test
    void explicitLegacyRewardWinsOverTheBundledDailyExample() throws Exception {
        var config = new YamlConfiguration();
        var defaults = new YamlConfiguration();
        defaults.set("axrewards.login-streaks.rewards.daily.placeholder-value", "bundled");
        config.setDefaults(defaults);
        config.set("login_streaks.rewards.daily.placeholder-value", "custom");
        var rewards = new RewardCommand(plugin(config), null);
        assertTrue(rewards.completeRewardTypes("d").contains("daily"));
        assertEquals("custom", rewards.getPlaceholderValue("DAILY", 0));
        config.set("axrewards.login-streaks.rewards.Daily.placeholder-value", "modern");
        assertEquals("modern", rewards.getPlaceholderValue("daily", 0));
    }

    @Test
    void legacyRewardCommandsTakePrecedenceOverNestedCommandsFromDefaults() {
        var config = new YamlConfiguration();
        var defaults = new YamlConfiguration();
        defaults.set("bonuses.7.commands", java.util.List.of("bundled"));
        config.setDefaults(defaults);
        for (Object value : java.util.List.of("custom", java.util.List.of("custom"))) {
            config.set("bonuses.7", value);
            var bonuses = config.getConfigurationSection("bonuses");
            assertNotNull(bonuses);
            assertEquals(java.util.List.of("custom"), RewardCommand.getConfiguredCommands(bonuses, 7));
        }
    }

    @Test void removedTypesAndCommandsNeverReturnFromBundledDefaults() throws Exception {
        var config = new YamlConfiguration();
        var defaults = new YamlConfiguration();
        String path = "axrewards.login-streaks.rewards.";
        defaults.set(path + "weekly.bonuses.3.commands", List.of("bundled"));
        defaults.set(path + "daily.bonuses.3.commands", List.of("bundled"));
        config.setDefaults(defaults);
        config.set(path + "daily.bonuses.3.placeholder-value", "custom");
        var rewards = new RewardCommand(plugin(config), null);
        assertEquals(List.of("daily"), rewards.completeRewardTypes(""));
        assertNull(rewards.getPlaceholderValue("weekly", 3));
        var bonuses = config.getConfigurationSection(path + "daily.bonuses");
        assertNotNull(bonuses);
        assertTrue(RewardCommand.getConfiguredCommands(bonuses, 3).isEmpty());
    }

    private RewardCommand command(StreakTestDatabase db, java.util.function.Predicate<String> dispatch) throws Exception {
        return command(db, dispatch, plugin(db.config));
    }

    private RewardCommand command(StreakTestDatabase db, java.util.function.Predicate<String> dispatch,
                                  JavaPlugin plugin) throws Exception {
        var scheduler = proxy(BukkitScheduler.class, (m, args) -> {
            main.execute((Runnable) args[1]);
            return null;
        });
        set(plugin, "server", proxy(Server.class, (m, args) -> switch (m.getName()) {
            case "getScheduler" -> scheduler;
            case "getConsoleSender", "getOfflinePlayerIfCached" -> null;
            case "getOnlinePlayers" -> db.onlinePlayers;
            case "getPlayer" -> db.onlinePlayers.stream().filter(p -> p.getUniqueId().equals(args[0])).findFirst().orElse(null);
            case "getPlayerExact" -> {
                var player = db.onlinePlayers.stream().filter(p -> p.getName().equals(args[0])).findFirst().orElse(null);
                if (disconnectAfterCheck) db.onlinePlayers.clear();
                yield player;
            }
            case "createProfile" -> proxy(PlayerProfile.class, (method, ignored) ->
                    CompletableFuture.completedFuture(proxy(PlayerProfile.class, (getter, a) ->
                            getter.getName().equals("getId") ? profileOwner : args[0])));
            case "dispatchCommand" -> dispatch.test((String) args[1]);
            default -> throw new AssertionError(m);
        }));
        return new RewardCommand(plugin, db.manager);
    }

    private UUID profileOwner = UUID.randomUUID();
    private boolean disconnectAfterCheck;
    private Executor main = Runnable::run;

    @ParameterizedTest @ValueSource(ints = {0, 28})
    void sameTickRewardPrecedesAdminEdit(int value) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var id = db.insert("Alex", 8, db.clock.instant().getEpochSecond());
            db.onlinePlayer(id, "Alex");
            var daily = db.config.createSection("axrewards.login-streaks.rewards.daily");
            daily.set("streak", true);
            daily.set("bonuses.7.commands", List.of("original"));
            daily.set("bonuses.28.commands", List.of("wrong"));
            var plugin = plugin(db.config);
            var tasks = new LinkedBlockingQueue<Runnable>();
            main = tasks::add;
            var sent = new java.util.ArrayList<String>();
            var rewards = command(db, sent::add, plugin);
            var replies = new java.util.ArrayList<String>();
            var sender = proxy(CommandSender.class, (m, args) -> { replies.add((String) args[0]); return null; });
            rewards.handleReward(sender, new String[]{value == 0 ? id.toString() : "Alex", "daily"});
            new StreakCommands(plugin, db.manager).handleSet(sender, new String[]{id.toString(), String.valueOf(value)});
            db.barrier(); // Let both lookups run before the next server tick.
            while (replies.size() < 3) {
                var task = tasks.poll(5, TimeUnit.SECONDS);
                assertNotNull(task, replies.toString());
                task.run();
            }
            assertEquals(List.of("original"), sent);
            assertEquals(value, db.manager.findStreakByUuidAsync(id).join().current);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,", "true,", "false,OldName", "true,OldName"})
    @ResourceLock(dev.shoam.PluginTestSupport.BUKKIT_STATE)
    void uncachedNameCommandPrecedesUuidReset(boolean reward, String reverseName) throws Exception {
        var bukkit = Bukkit.class.getDeclaredField("server");
        bukkit.setAccessible(true);
        var previous = bukkit.get(null);
        try (var db = new StreakTestDatabase(directory, null)) {
            var id = db.insert(reverseName == null ? "Alex" : reverseName, 7, db.clock.instant().getEpochSecond());
            if (reverseName != null) db.offlineNames.put(id, reverseName);
            var daily = db.config.createSection("axrewards.login-streaks.rewards.daily");
            daily.set("streak", true);
            daily.set("bonuses.7.commands", List.of("original"));
            var plugin = plugin(db.config);
            var tasks = new LinkedBlockingQueue<Runnable>();
            var sent = new java.util.ArrayList<String>();
            var profile = new CompletableFuture<PlayerProfile>();
            var scheduler = proxy(BukkitScheduler.class, (m, args) -> {
                tasks.add((Runnable) args[1]);
                return null;
            });
            var offline = proxy(OfflinePlayer.class, (m, args) -> switch (m.getName()) {
                case "getUniqueId" -> id;
                case "getName" -> reverseName;
                case "hasPlayedBefore" -> true;
                case "isOnline" -> false;
                default -> throw new AssertionError(m);
            });
            var server = proxy(Server.class, (m, args) -> switch (m.getName()) {
                case "getScheduler" -> scheduler;
                case "getConsoleSender", "getOfflinePlayerIfCached", "getPlayer" -> null;
                case "getOnlinePlayers" -> List.of();
                case "getOfflinePlayer" -> offline;
                case "createProfile" -> proxy(PlayerProfile.class, (method, ignored) -> profile);
                case "dispatchCommand" -> sent.add((String) args[1]);
                default -> throw new AssertionError(m);
            });
            bukkit.set(null, server);
            set(plugin, "server", server);
            var replies = new java.util.ArrayList<String>();
            var sender = proxy(CommandSender.class, (m, args) -> { replies.add((String) args[0]); return null; });
            var commands = new StreakCommands(plugin, db.manager);
            if (reward) new RewardCommand(plugin, db.manager).handleReward(sender, new String[]{"Alex", "daily"});
            else commands.handleSet(sender, new String[]{"Alex", "12"});
            commands.handleSet(sender, new String[]{id.toString(), "0"});
            // Drain both the UUID read and any reset it scheduled before resolving Alex.
            db.barrier();
            db.barrier();
            assertEquals(7, db.manager.findStreakByUuidAsync(id).join().current);
            profile.complete(proxy(PlayerProfile.class, (m, args) -> m.getName().equals("getId") ? id : "Alex"));
            while (replies.size() < (reward ? 3 : 2)) {
                var task = tasks.poll(5, TimeUnit.SECONDS);
                assertNotNull(task, replies.toString());
                task.run();
            }
            var saved = db.manager.findStreakByUuidAsync(id).join();
            assertEquals(0, saved.current);
            assertEquals(reward ? 8 : 12, saved.highest);
            assertEquals(reward ? List.of("original") : List.of(), sent);
        } finally {
            bukkit.set(null, previous);
        }
    }

    @Test void uncachedNameBetweenUuidCommandsWaitsOnlyForTheMatchingPlayer() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var id = UUID.randomUUID();
            var first = new CompletableFuture<Integer>();
            var write = new CompletableFuture<Integer>();
            db.manager.inCommandOrder(id.toString(), () -> first);
            var named = db.manager.inCommandOrder("Alex", () ->
                    db.manager.beforeCommandRead("Alex", id).thenCompose(ignored -> write));
            db.offlineNames.put(id, "PreviousName");
            var other = new CompletableFuture<Void>();
            db.manager.inCommandOrder("Other", () -> other);
            var last = db.manager.inCommandOrder(id.toString(), () -> CompletableFuture.completedFuture(3));
            var bob = UUID.randomUUID();
            db.onlinePlayer(bob, "Bob");
            var unrelated = db.manager.inCommandOrder(bob.toString(), () -> CompletableFuture.completedFuture(4));
            assertTrue(unrelated.isDone());
            write.complete(2);
            assertFalse(named.isDone());
            assertFalse(last.isDone());
            first.completeExceptionally(new IllegalStateException("failed command"));
            assertEquals(2, named.get(5, TimeUnit.SECONDS));
            assertEquals(3, last.get(5, TimeUnit.SECONDS));
            other.complete(null);
        }
    }

    @Test void cacheEvictionDoesNotMakeTheActiveCommandWaitForItself() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var id = UUID.randomUUID();
            db.onlinePlayer(id, "Alex");
            var profile = new CompletableFuture<UUID>();
            var first = db.manager.inCommandOrder("Alex", () ->
                    profile.thenCompose(uuid -> db.manager.beforeCommandRead("Alex", uuid)));
            db.onlinePlayers.clear();
            var second = db.manager.inCommandOrder("Alex", () -> db.manager.beforeCommandRead("Alex", id));
            assertFalse(second.isDone());
            profile.complete(id);
            assertTrue(first.isDone());
            second.get(5, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void unresolvedNameDoesNotDelayKnownUnrelatedUuidOrLaterCommands(boolean online) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var alice = new CompletableFuture<UUID>();
            var pending = db.manager.inCommandOrder("Alice", () ->
                    alice.thenCompose(id -> db.manager.beforeCommandRead("Alice", id)));
            var id = db.insert("Bob", 12, db.clock.instant().getEpochSecond());
            Player player = online ? db.onlinePlayer(id, "Bob") : null;
            if (!online) db.offlineNames.put(id, "Bob");
            var status = db.manager.inCommandOrder(id.toString(), () -> db.manager.getStatusAsync(id, "Bob", player));
            assertEquals(12, status.get(2, TimeUnit.SECONDS).current());
            var next = db.manager.inCommandOrder("Bob", () -> CompletableFuture.completedFuture(7));
            assertEquals(7, next.get(2, TimeUnit.SECONDS));
            assertFalse(pending.isDone());
            alice.complete(UUID.randomUUID());
            pending.get(2, TimeUnit.SECONDS);
        }
    }

    @Test void unrelatedUuidDoesNotWaitForAnotherPlayersWrite() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var profile = new CompletableFuture<UUID>();
            var write = new CompletableFuture<Void>();
            var pending = db.manager.inWriteOrder("Alex", () -> profile.thenCompose(id ->
                    db.manager.beforeCommandRead("Alex", id)).thenCompose(ignored -> write));

            var online = UUID.randomUUID();
            db.onlinePlayer(online, "Bob");
            var offline = UUID.randomUUID();
            db.offlineNames.put(offline, "Carol");
            var bob = db.manager.inWriteOrder(online.toString(), () -> CompletableFuture.completedFuture(1));
            var carol = db.manager.inWriteOrder(offline.toString(), () -> CompletableFuture.completedFuture(2));
            assertTrue(bob.isDone());
            assertFalse(carol.isDone());

            profile.complete(UUID.randomUUID());
            assertEquals(2, carol.get(5, TimeUnit.SECONDS));
            assertFalse(pending.isDone());
            write.complete(null);
            pending.get(5, TimeUnit.SECONDS);
        }
    }

    @Test void matchingNameStillOrdersUuidAfterLookupAndWrite() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var id = UUID.randomUUID();
            var profile = new CompletableFuture<UUID>();
            var write = new CompletableFuture<Void>();
            db.manager.inCommandOrder("aLeX", () -> profile.thenCompose(uuid ->
                    db.manager.beforeCommandRead("aLeX", uuid)).thenCompose(ignored -> write));
            db.onlinePlayer(id, "Alex");
            var status = db.manager.inCommandOrder(id.toString(), () -> CompletableFuture.completedFuture(7));
            assertFalse(status.isDone());
            profile.complete(id);
            assertFalse(status.isDone());
            write.complete(null);
            assertEquals(7, status.get(2, TimeUnit.SECONDS));
        }
    }

    @Test void failedLookupReleasesOnlyItsPlayersQueue() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var lookup = new CompletableFuture<Integer>();
            db.manager.inCommandOrder("Alex", () -> lookup);
            var id = UUID.randomUUID();
            var byId = db.manager.inCommandOrder(id.toString(), () -> CompletableFuture.completedFuture(1));
            db.onlinePlayer(id, "Alex");
            var next = db.manager.inCommandOrder("alex", () -> CompletableFuture.completedFuture(2));
            assertFalse(byId.isDone());
            assertFalse(next.isDone());
            assertTrue(db.manager.inCommandOrder("Other", () -> CompletableFuture.completedFuture(1)).isDone());
            lookup.completeExceptionally(new IllegalStateException("unavailable"));
            assertEquals(1, byId.get(5, TimeUnit.SECONDS));
            assertEquals(2, next.get(5, TimeUnit.SECONDS));
        }
    }

    @Test void missingRecoveryUuidNeverFallsBackToLinkedProfile() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var rewards = command(db, Assertions::fail);
            var error = assertThrows(java.util.concurrent.CompletionException.class,
                    () -> rewards.resolveRewardTarget(UUID.randomUUID().toString(), "daily", "7/1").join());
            assertTrue(error.getCause().getMessage().contains("No pending reward"));
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void disconnectBeforeDispatchClearsOnlyFreshJournals(boolean resume) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var id = db.insert("Alex", 7, db.clock.instant().getEpochSecond());
            var target = new StreakTargetResolver.Target(id, "Alex", null, null, null, null, null, "Alex");
            var bonuses = db.config.createSection("bonuses");
            bonuses.set("7.commands", List.of("give %player%"));
            var rewards = command(db, cmd -> { throw new AssertionError(cmd); });
            db.onlinePlayer(id, "Alex");
            if (resume) {
                var failed = command(db, cmd -> false);
                assertThrows(java.util.concurrent.CompletionException.class,
                        () -> failed.claimReward(target, "daily", bonuses, true, null).join());
            }
            disconnectAfterCheck = true;
            var error = assertThrows(java.util.concurrent.CompletionException.class,
                    () -> rewards.claimReward(target, "daily", bonuses, true, resume ? "7/1" : null).join());
            assertTrue(error.getMessage().contains("Cannot verify reward recipient"));
            assertEquals(resume ? "Alex" : null, db.manager.findPendingRewardNameAsync(id, "daily", "7/1").join());
            assertEquals(7, db.manager.findStreakByUuidAsync(id).join().current);
        }
    }

    @Test void independentRewardAfterRecordedDeliveryAndPendingPagination() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var bonuses = db.config.createSection("bonuses");
            bonuses.set("0.commands", List.of("bonus"));
            var sent = new java.util.ArrayList<String>();
            var rewards = command(db, sent::add);
            db.execute("CREATE TRIGGER fail_clear BEFORE DELETE ON streak_pending_rewards BEGIN SELECT RAISE(ABORT, 'fail'); END");
            var target = new StreakTargetResolver.Target(UUID.randomUUID(), "Alex", null, null, null, null, null, "Alex");
            assertThrows(java.util.concurrent.CompletionException.class,
                    () -> rewards.claimReward(target, "hourly", bonuses, false, null).join());
            db.execute("DROP TRIGGER fail_clear");
            try (var insert = db.writer.prepareStatement(
                    "INSERT INTO streak_pending_rewards SELECT ?, payload, id FROM streak_pending_rewards LIMIT 1")) {
                for (int i = 0; i < 10; i++) {
                    insert.setString(1, UUID.randomUUID().toString());
                    insert.executeUpdate();
                }
            }
            assertTrue(db.manager.pendingRewardsAsync(1).join().getLast().endsWith("pending --page=2"));
            assertEquals(1, db.manager.pendingRewardsAsync(2).join().size());
            db.clock.advance(Duration.ofHours(1));
            rewards.claimReward(target, "hourly", bonuses, false, null).join();
            assertEquals(List.of("bonus", "bonus"), sent);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedDispatchStopsAtTheFailedCommandAndKeepsTheOriginalStreak(boolean throwsException) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            long last = db.clock.instant().getEpochSecond() - 3600;
            var id = db.insert("Alex", 7, last);
            profileOwner = id; // Verified offline owner.
            var target = new StreakTargetResolver.Target(id, "Alex", null, null, null, null, null, "Alex");
            var bonuses = db.config.createSection("bonuses");
            bonuses.set("7.commands", List.of("give %player%", "second", "third"));
            var sent = new java.util.ArrayList<String>();
            var rewards = command(db, cmd -> {
                sent.add(cmd);
                if (throwsException && cmd.equals("second")) throw new IllegalStateException();
                return !cmd.equals("second");
            });
            var failure = assertThrows(java.util.concurrent.CompletionException.class,
                    () -> rewards.claimReward(target, "daily", bonuses, true, null).join());
            assertTrue(failure.getMessage().contains("1/3"));
            assertEquals(List.of("give Alex", "second"), sent);
            var saved = db.manager.findStreakByUuidAsync(id).join();
            assertEquals(7, saved.current);
            assertEquals(last, saved.lastClaim);
            var retried = new java.util.ArrayList<String>();
            var retry = command(db, retried::add);
            assertThrows(java.util.concurrent.CompletionException.class,
                    () -> retry.claimReward(target, "daily", bonuses, true, "3/2").join());
            bonuses.set("7.commands", List.of("hourly"));
            retry.claimReward(target, "hourly", bonuses, false, null).join();
            bonuses.set("7.commands", List.of("changed"));
            assertEquals(8, retry.claimReward(target, "daily", bonuses, true, "7/2").join().currentStreak());
            bonuses.set("7.commands", List.of("first", "second", "third"));
            assertThrows(java.util.concurrent.CompletionException.class,
                    () -> retry.claimReward(target, "daily", bonuses, true, "7/2").join());
            assertEquals(8, db.manager.findStreakByUuidAsync(id).join().current);
            assertEquals(List.of("hourly", "second", "third"), retried);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void newestPendingClaimWinsInEitherRecoveryOrder(boolean newestFirst) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var id = db.insert("Alex", 7, db.clock.instant().getEpochSecond());
            var target = new StreakTargetResolver.Target(id, "Alex", null, null, null, null, null, "Alex");
            var bonuses = db.config.createSection("bonuses");
            bonuses.set("7.commands", List.of("fail"));
            var rewards = command(db, cmd -> false);
            for (String type : List.of("first", "second")) {
                db.clock.advance(Duration.ofDays(1));
                assertThrows(java.util.concurrent.CompletionException.class,
                        () -> rewards.claimReward(target, type, bonuses, true, null).join());
            }
            for (String type : newestFirst ? List.of("second", "first") : List.of("first", "second"))
                rewards.claimReward(target, type, null, true, "7/2").join();
            assertEquals(db.clock.instant().getEpochSecond(), db.manager.findStreakByUuidAsync(id).join().lastClaim);
            assertTrue(db.manager.pendingRewardsAsync(1).join().isEmpty());
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void newLinkWaitsForRecoveryOnEitherProfile(boolean onJava) throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            db.config.set(LoginStreakManager.STREAK_LINKING_TYPE_SETTING, "reset");
            var javaId = UUID.randomUUID();
            var bedrock = UUID.randomUUID();
            var id = onJava ? javaId : bedrock;
            var target = new StreakTargetResolver.Target(id, "Alex", null, null, null, null, null, id.toString());
            var bonuses = db.config.createSection("bonuses");
            bonuses.set("0.commands", List.of("fail"));
            var rewards = command(db, cmd -> false);
            assertThrows(java.util.concurrent.CompletionException.class,
                    () -> rewards.claimReward(target, "daily", bonuses, true, null).join());
            var blocked = assertThrows(java.util.concurrent.CompletionException.class,
                    () -> db.manager.processClaimAsync(javaId, "Java", true, null, bedrock).join());
            assertTrue(blocked.getMessage().contains("/sham streak reward pending"));
            assertNull(db.manager.findStreakByUuidAsync(javaId).join());
            rewards.claimReward(target, "daily", null, true, "0/2").join();
            assertEquals(1, db.manager.processClaimAsync(javaId, "Java", true, null, bedrock).join().currentStreak());
            assertEquals(2, db.manager.processClaimAsync(javaId, "Java", true, null, bedrock).join().currentStreak());
        }
    }

    @Test void laterClaimsAndAdminEditsSurviveRecoveryOfMultipleFailures() throws Exception {
        String url = "jdbc:sqlite:" + directory.resolve("pending.db");
        var id = UUID.randomUUID();
        var target = new StreakTargetResolver.Target(id, "Alex", null, null, null, null, null, "Alex");
        var sent = new java.util.ArrayList<String>();
        try (var db = new StreakTestDatabase(url, null, 60_000)) {
            db.manager.setStreakAsync(id, "Alex", 7, true).join();
            var bonuses = db.config.createSection("bonuses");
            var rewards = command(db, cmd -> !cmd.equals("fail") && sent.add(cmd));
            for (int i = 1; i <= 2; i++) {
                bonuses.set("7.commands", List.of("first", "fail", "tail" + i));
                assertThrows(java.util.concurrent.CompletionException.class,
                        () -> rewards.claimReward(target, "daily", bonuses, true, null).join());
            }
            bonuses.set("7.commands", List.of("next"));
            assertEquals(8, rewards.claimReward(target, "daily", bonuses, true, null).join().currentStreak());
            assertEquals(9, rewards.claimReward(target, "weekly", bonuses, true, null).join().currentStreak());
        }
        try (var db = new StreakTestDatabase(url, null, 60_000)) {
            var rewards = command(db, sent::add);
            var entries = db.manager.pendingRewardsAsync(1).join();
            assertEquals(2, entries.size());
            assertThrows(java.util.concurrent.CompletionException.class,
                    () -> rewards.claimReward(target, "daily", null, true, "7/3").join());
            String resume = "7/3" + entries.getLast().substring(entries.getLast().lastIndexOf('@'));
            rewards.claimReward(target, "DAILY", null, true, resume).join();
            assertEquals(9, db.manager.findStreakByUuidAsync(id).join().current);
            assertThrows(java.util.concurrent.CompletionException.class,
                    () -> rewards.claimReward(target, "daily", null, true, resume).join());
            db.manager.setStreakAsync(id, "Alex", 4, true).join();
            rewards.claimReward(target, "daily", null, true, "7/3").join();
            assertEquals(4, db.manager.findStreakByUuidAsync(id).join().current);
            assertEquals(List.of("first", "first", "next", "next", "tail2", "tail1"), sent);
            assertTrue(db.manager.pendingRewardsAsync(1).join().isEmpty());
        }
    }

    @Test void legacyJournalSurvivesMigrationAndAdminReset() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var id = db.insert("Alex", 7, db.clock.instant().getEpochSecond());
            var target = new StreakTargetResolver.Target(id, "Alex", null, null, null, null, null, "Alex");
            var bonuses = db.config.createSection("bonuses");
            bonuses.set("7.commands", List.of("fail"));
            var rewards = command(db, cmd -> false);
            assertThrows(java.util.concurrent.CompletionException.class,
                    () -> rewards.claimReward(target, "daily", bonuses, true, null).join());
            db.execute("ALTER TABLE streak_pending_rewards RENAME TO fixture");
            db.execute("CREATE TABLE streak_pending_rewards (uuid TEXT PRIMARY KEY, payload TEXT NOT NULL)");
            db.execute("INSERT INTO streak_pending_rewards SELECT uuid, json_remove(payload, '$.delivery.id') FROM fixture");
            LoginStreakManager.initializeSchema(db.writer);
            assertTrue(db.manager.pendingRewardsAsync(1).join().getFirst().endsWith("@legacy"));
            db.manager.setStreakAsync(id, "Alex", 0, true).join();
            rewards.claimReward(target, "daily", null, true, "7/2@legacy").join();
            assertEquals(0, db.manager.findStreakByUuidAsync(id).join().current);
            assertTrue(db.manager.pendingRewardsAsync(1).join().isEmpty());
        }
    }

    @Test void initialAndResumedCommandsRequireTheOriginalOwnerOfTheName() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            var id = db.insert("Alex", 7, db.clock.instant().getEpochSecond());
            var target = new StreakTargetResolver.Target(id, "Alex", null, null, null, null, null, id.toString());
            var bonuses = db.config.createSection("bonuses");
            bonuses.set("7.commands", List.of("give %player%"));
            var rejected = assertThrows(java.util.concurrent.CompletionException.class,
                    () -> command(db, cmd -> { throw new AssertionError(cmd); }).claimReward(target, "daily", bonuses, true, null).join());
            assertTrue(rejected.getMessage().contains("Cannot verify reward recipient"));
            assertNull(db.manager.findPendingRewardNameAsync(id, "daily", "7/1").join());
            db.onlinePlayer(id, "Alex");
            assertThrows(java.util.concurrent.CompletionException.class,
                    () -> command(db, cmd -> false).claimReward(target, "daily", bonuses, true, null).join());
            db.onlinePlayers.clear();
            var sent = new java.util.ArrayList<String>();
            var retry = command(db, sent::add);
            var mismatch = assertThrows(java.util.concurrent.CompletionException.class,
                    () -> retry.claimReward(target, "daily", bonuses, true, "7/1").join());
            assertTrue(mismatch.getMessage().contains("Cannot verify reward recipient"));
            assertTrue(sent.isEmpty());
            db.onlinePlayer(id, "Alex");
            assertEquals(8, retry.claimReward(target, "daily", bonuses, true, "7/1").join().currentStreak());
            assertEquals(List.of("give Alex"), sent);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rewardRecoveryCommitsTheOriginalClaimAfterRestartWithoutDispatchingAgain(boolean deliveryWasRecorded)
            throws Exception {
        String url = "jdbc:sqlite:" + directory.resolve("reward-recovery.db");
        UUID uuid = UUID.randomUUID();
        var target = new StreakTargetResolver.Target(uuid, "Alex", null, null, null, null, null, "Alex");
        long claimTime;
        var sent = new java.util.ArrayList<String>();
        try (var db = new StreakTestDatabase(url, null, 60_000)) {
            claimTime = db.clock.instant().getEpochSecond();
            db.insert(uuid, "Alex", 7, 7, claimTime - 3600, 0, 1);
            final String triggerBody = " BEGIN SELECT RAISE(ABORT, 'injected write failure'); END";
            db.execute(deliveryWasRecorded
                    ? "CREATE TRIGGER fail_save BEFORE UPDATE ON streaks" + triggerBody
                    : "CREATE TRIGGER fail_save BEFORE UPDATE ON streak_pending_rewards" + triggerBody);
            var bonuses = db.config.createSection("bonuses");
            bonuses.set("7.commands", List.of("first", "second"));
            var rewards = command(db, sent::add);

            var failure = assertThrows(java.util.concurrent.CompletionException.class,
                    () -> rewards.claimReward(target, "daily", bonuses, true, null).join());
            assertTrue(failure.getMessage().contains("--resume=7/3"));
            assertEquals(List.of("first", "second"), sent);
            assertEquals(7, db.manager.findStreakByUuidAsync(uuid).join().current);
        }

        try (var db = new StreakTestDatabase(url, null, 60_000)) {
            db.execute("DROP TRIGGER fail_save");
            String entry = db.manager.pendingRewardsAsync(1).join().getFirst();
            assertTrue(entry.contains(uuid + " daily"));
            assertTrue(entry.contains(deliveryWasRecorded ? "delivery recorded" : "verify delivery"));
            db.clock.advance(Duration.ofDays(7));
            var plugin = plugin(db.config);
            var rewards = command(db, sent::add, plugin);
            if (!deliveryWasRecorded) {
                rewards.claimReward(target, "weekly", null, false, null).join();
                var reply = new CompletableFuture<String>();
                var sender = proxy(CommandSender.class, (method, args) -> {
                    assertEquals("sendMessage", method.getName());
                    reply.complete((String) args[0]);
                    return null;
                });
                assertTrue(rewards.handleReward(sender, new String[]{uuid.toString(), "daily", "--resume=7/3"}));
                assertTrue(reply.get(5, TimeUnit.SECONDS).contains("Resumed reward daily"));
            } else {
                assertEquals(8, rewards.claimReward(target, "daily", null, true, "7/3").join().currentStreak());
            }
            assertEquals(List.of("first", "second"), sent);
            var saved = db.manager.findStreakByUuidAsync(uuid).join();
            assertEquals(8, saved.current);
            assertEquals(claimTime, saved.lastClaim);
            assertTrue(db.manager.pendingRewardsAsync(1).join().isEmpty());
            assertNull(db.manager.findPendingRewardNameAsync(uuid, "daily", "7/1").join());
        }
    }

    @Test
    void permissionFailureCannotResetAnOfflineStreakOrPayTheWrongTier() throws Exception {
        try (var db = new StreakTestDatabase(directory, (uuid, name) ->
                CompletableFuture.failedFuture(new IllegalStateException("Unavailable")))) {
            long last = db.clock.instant().minus(Duration.ofDays(4)).getEpochSecond();
            var id = db.insert("Alex", 7, last);
            var target = new StreakTargetResolver.Target(id, "Alex", null, null, null, null, null, "Alex");
            var bonuses = db.config.createSection("bonuses");
            bonuses.set("0.commands", List.of("base"));
            var sent = new java.util.ArrayList<String>();
            var rewards = command(db, sent::add);
            assertThrows(java.util.concurrent.CompletionException.class,
                    () -> rewards.claimReward(target, "daily", bonuses, true, null).join());
            assertThrows(java.util.concurrent.CompletionException.class,
                    () -> db.manager.processClaimAsync(id, "Alex", true).join());
            assertTrue(sent.isEmpty());
            assertNull(db.manager.findPendingRewardNameAsync(id, "daily", "7/1").join());
            var saved = db.manager.findStreakByUuidAsync(id).join();
            assertEquals(7, saved.current);
            assertEquals(last, saved.lastClaim);
        }
    }

    @ParameterizedTest
    @CsvSource({"weekly, 0, false", "daily, 86399, false", "daily, 86400, false", "daily, 86400, true"})
    void ordinaryClaimAfterRecordedDeliveryIsIndependentOfStreakPeriod(String type, long elapsed, boolean legacy)
            throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            long now = db.clock.instant().getEpochSecond();
            var id = db.insert("Alex", 7, now - 3600);
            var target = new StreakTargetResolver.Target(id, "Alex", null, null, null, null, null, "Alex");
            var bonuses = db.config.createSection("bonuses");
            bonuses.set("7.commands", List.of("original"));
            bonuses.set("8.commands", List.of("next"));
            var sent = new java.util.ArrayList<String>();
            var rewards = command(db, sent::add);
            db.execute("CREATE TRIGGER fail_save BEFORE UPDATE ON streaks "
                    + "BEGIN SELECT RAISE(ABORT, 'injected write failure'); END");
            assertThrows(java.util.concurrent.CompletionException.class,
                    () -> rewards.claimReward(target, "daily", bonuses, true, null).join());
            db.execute("DROP TRIGGER fail_save");
            // Older journals may have a separate claim timestamp.
            if (legacy) db.execute("UPDATE streak_pending_rewards SET payload = json_set(payload, '$.claimedAt', 1)");
            db.clock.advance(Duration.ofSeconds(elapsed));
            boolean weekly = type.equals("weekly");
            var result = rewards.claimReward(target, type, bonuses, !weekly, null).join();
            boolean next = !weekly;
            assertEquals(next ? 9 : 8, result.currentStreak());
            assertEquals(List.of("original", "next"), sent);
            assertEquals(next ? now + elapsed : now, db.manager.findStreakByUuidAsync(id).join().lastClaim);
            assertNull(db.manager.findPendingRewardNameAsync(id, "daily", "7/1").join());
        }
    }

    @Test
    void rewardCommandsWaitForTheRecoveryRecordToBeSaved() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            UUID uuid = db.insert("Alex", 7, db.clock.instant().getEpochSecond());
            var target = new StreakTargetResolver.Target(uuid, "Alex", null, null, null, null, null, "Alex");
            var bonuses = db.config.createSection("bonuses");
            bonuses.set("7.commands", List.of("first"));
            var sent = new java.util.ArrayList<String>();
            db.execute("""
                    CREATE TRIGGER fail_journal BEFORE INSERT ON streak_pending_rewards
                    BEGIN SELECT RAISE(ABORT, 'injected write failure'); END
                    """);

            assertThrows(java.util.concurrent.CompletionException.class,
                    () -> command(db, sent::add).claimReward(target, "daily", bonuses, true, null).join());
            assertTrue(sent.isEmpty());
            assertEquals(7, db.manager.findStreakByUuidAsync(uuid).join().current);
            assertNull(db.manager.findPendingRewardNameAsync(uuid, "daily", "7/1").join());
        }
    }

    @Test
    void spacedBedrockNameOnlyBlocksRewardsThatSubstituteItAtTheSelectedTier() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            String name = ".Foo Bar";
            UUID uuid = db.insert(name, 6, db.clock.instant().getEpochSecond());
            var command = command(db, "say daily reward"::equals);
            var bonuses = db.config.createSection("bonuses");
            bonuses.set("3.commands", List.of("say daily reward"));
            bonuses.set("7.commands", List.of("eco give %player% 5"));
            var target = new StreakTargetResolver.Target(uuid, name, null, null, uuid, name, null, uuid.toString());

            var allowed = command.claimReward(target, "daily", bonuses, true, null).get(5, TimeUnit.SECONDS);
            assertEquals(7, allowed.currentStreak());
            db.clock.advance(Duration.ofDays(1));
            assertNull(command.claimReward(target, "daily", bonuses, true, null).get(5, TimeUnit.SECONDS));
            var stored = db.manager.findStreakByUuidAsync(uuid).get(5, TimeUnit.SECONDS);
            assertEquals(7, stored.current);
            assertEquals(db.clock.instant().minus(Duration.ofDays(1)).getEpochSecond(), stored.lastClaim);
        }
    }

    @Test
    void linkingOneAccountKeepsRewardPreviewsForTheOwnerAndOtherPlayers() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            String rewards = "axrewards.login-streaks.rewards.";
            db.config.set(rewards + "daily.streak", true);
            db.config.set(rewards + "daily.placeholder-value", "10");
            db.config.set(rewards + "weekly.placeholder-value", "50");
            var plugin = plugin(db.config);
            var expansion = new RewardPlaceholders(plugin, db.manager, new RewardCommand(plugin, db.manager));
            long now = db.clock.instant().getEpochSecond();
            UUID java = db.insert("Java", 4, now - 1);
            UUID bedrock = db.insert(".Bedrock", 7, now);
            var owner = db.onlinePlayer(java, "Java");
            var other = db.onlinePlayer(db.insert("Other", 12, now), "Other");
            db.manager.getRewardPreviewStreak(owner);
            db.manager.getRewardPreviewStreak(other);
            db.barrier();
            db.manager.findStreakByUuidAsync(java, "Java", bedrock).get(5, TimeUnit.SECONDS);
            assertEquals(7, db.manager.getRewardPreviewStreak(owner));
            assertEquals(12, db.manager.getRewardPreviewStreak(other));
            assertEquals("0", expansion.onPlaceholderRequest(owner, "reward_daily"));
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, false);
            assertEquals("10", expansion.onPlaceholderRequest(owner, "reward_daily"));
            db.config.set(LoginStreakManager.STREAK_TRANSFERS_SETTING, true);
            assertEquals("50", expansion.onPlaceholderRequest(owner, "reward_weekly"));
            assertEquals("10", expansion.onPlaceholderRequest(other, "reward_daily"));
            db.manager.forgetRewardPreview(java);
            db.manager.getRewardPreviewStreak(owner);
            db.barrier();
            assertEquals("0", expansion.onPlaceholderRequest(owner, "reward_daily"));
            db.clock.advance(Duration.ofDays(1));
            assertEquals("10", expansion.onPlaceholderRequest(owner, "reward_daily"));
            db.config.set(LoginStreakManager.STREAK_LINKING_TYPE_SETTING, "reset");
            db.manager.findStreakByUuidAsync(java, "Java", UUID.randomUUID()).join();
            assertEquals(0, db.manager.getRewardPreviewStreak(owner));
        }
    }

    @Test
    void onlineSnapshotsFollowClaimsAdminEditsGraceAndPauseWithoutBlockingMenus() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            db.config.set("axrewards.login-streaks.player_cache_max_entries", 0);
            String daily = "axrewards.login-streaks.rewards.daily";
            db.config.set(daily + ".placeholder-value", "0");
            db.config.set(daily + ".bonuses.3.placeholder-value", "5");
            db.config.set(daily + ".bonuses.7.placeholder-value", "15");
            UUID uuid = db.insert("A", 3, db.clock.instant().getEpochSecond());
            Player player = player(uuid);
            var plugin = plugin(db.config);
            var expansion = new RewardPlaceholders(plugin, db.manager, new RewardCommand(plugin, db.manager));
            assertEquals("shamplugin", expansion.getIdentifier());
            assertEquals("27.1.0", expansion.getVersion());
            assertTrue(expansion.persist());
            assertNull(expansion.onPlaceholderRequest(player, "unknown"));
            assertEquals("0", expansion.onPlaceholderRequest(null, "reward_daily"));
            assertEquals("0", expansion.onPlaceholderRequest(player, "reward_daily")); // Starts the async load.
            db.barrier();
            assertEquals("5", expansion.onPlaceholderRequest(player, "reward_daily"));
            assertEquals(3, db.manager.processClaimAsync(uuid, "A", true, player)
                    .get(5, TimeUnit.SECONDS).rewardStreak());
            assertEquals(4, db.manager.getRewardPreviewStreak(player));
            db.manager.setStreakAsync(uuid, "A", 7, true).get(5, TimeUnit.SECONDS);
            assertEquals("15", expansion.onPlaceholderRequest(player, "REWARD_DAILY"));
            db.clock.advance(Duration.ofDays(3)); // Two grace windows preserve the streak.
            assertEquals("15", expansion.onPlaceholderRequest(player, "reward_daily"));
            db.clock.advance(Duration.ofDays(2));
            assertEquals("0", expansion.onPlaceholderRequest(player, "reward_daily"));
            db.config.set("axrewards.login-streaks.pause", true);
            assertEquals("15", expansion.onPlaceholderRequest(player, "reward_daily"));
            db.manager.forgetRewardPreview(uuid);
            assertEquals("0", expansion.onPlaceholderRequest(player, "reward_daily"));
            db.barrier();
            assertEquals("15", expansion.onPlaceholderRequest(player, "reward_daily"));
        }
    }

    @Test void asyncPreviewUsesCachedPermissions() throws Exception {
        try (var db = new StreakTestDatabase(directory, null)) {
            db.config.set("axrewards.login-streaks.default_grace_per_cycle", 0);
            UUID id = db.insert("Alex", 7, db.clock.instant().minus(Duration.ofDays(2)).getEpochSecond());
            db.manager.getRewardPreviewStreak(db.onlinePlayer(id, "Alex", "shamplugin.graces.2"));
            db.barrier();
            Player async = proxy(Player.class, (method, args) -> switch (method.getName()) {
                case "getUniqueId" -> id;
                case "isOnline" -> false;
                default -> throw new AssertionError(method);
            });
            assertEquals(7, CompletableFuture.supplyAsync(() -> db.manager.getRewardPreviewStreak(async)).join());
        }
    }

    private static Player player(UUID uuid) {
        return proxy(Player.class,
                (method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uuid;
                    case "getName" -> "A";
                    case "getEffectivePermissions" -> Set.of();
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static JavaPlugin plugin(YamlConfiguration config) throws Exception {
        return plugin(config, TestPlugin.class);
    }

    private static JavaPlugin plugin(YamlConfiguration config, Class<? extends JavaPlugin> type) throws Exception {
        JavaPlugin plugin = allocate(type);
        set(plugin, "newConfig", config);
        var description = new PluginDescriptionFile("ShamPlugin", "27.1.0", "dev.shoam.Manager");
        set(plugin, "description", description);
        set(plugin, "pluginMeta", description);
        return plugin;
    }

    private static final class TestPlugin extends JavaPlugin { }
}
