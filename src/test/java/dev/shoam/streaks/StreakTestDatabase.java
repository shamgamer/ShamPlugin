package dev.shoam.streaks;

import dev.shoam.streaks.LoginStreakManager.GraceOverrideResolver;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static dev.shoam.PluginTestSupport.proxy;

/** File-backed fixtures exercise the same isolated WAL reader/writer setup as production. */
final class StreakTestDatabase implements AutoCloseable {
    final YamlConfiguration config = new YamlConfiguration();
    final MutableClock clock = new MutableClock();
    final Connection writer;
    final Connection reader;
    final LoginStreakManager manager;
    final AtomicInteger rowsRead = new AtomicInteger();
    final AtomicInteger queries = new AtomicInteger();
    final AtomicInteger failAfterRows = new AtomicInteger(Integer.MAX_VALUE);
    final List<LogRecord> warnings = new CopyOnWriteArrayList<>();
    final List<Player> onlinePlayers = new CopyOnWriteArrayList<>();
    final java.util.Map<UUID, String> offlineNames = new java.util.HashMap<>();
    final AtomicInteger onlineSnapshots = new AtomicInteger();
    private final ExecutorService serverExecutor = Executors.newSingleThreadExecutor(
            task -> new Thread(task, "Streak-Test-Server"));

    StreakTestDatabase(Path directory, GraceOverrideResolver resolver) throws Exception {
        this(directory, resolver, 60_000L);
    }

    StreakTestDatabase(Path directory, GraceOverrideResolver resolver, long timeoutMillis) throws Exception {
        this("jdbc:sqlite:" + directory.resolve(UUID.randomUUID() + ".db"), resolver, timeoutMillis);
    }

    StreakTestDatabase(String url, GraceOverrideResolver resolver, long timeoutMillis) throws Exception {
        writer = DriverManager.getConnection(url);
        LoginStreakManager.enableWal(writer);
        LoginStreakManager.initializeSchema(writer);
        reader = DriverManager.getConnection(url);
        LoginStreakManager.configureReader(reader);
        Logger logger = Logger.getLogger("streak-test-" + UUID.randomUUID());
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord record) { warnings.add(record); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        BukkitScheduler scheduler = (BukkitScheduler) Proxy.newProxyInstance(BukkitScheduler.class.getClassLoader(),
                new Class<?>[]{BukkitScheduler.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("runTask")) throw new AssertionError(method.getName());
                    serverExecutor.submit((Runnable) args[1]);
                    return null;
                });
        Thread primary = Thread.currentThread();
        Server server = (Server) Proxy.newProxyInstance(Server.class.getClassLoader(), new Class<?>[]{Server.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isPrimaryThread" -> Thread.currentThread() == primary || Thread.currentThread().getName().equals("Streak-Test-Server");
                    case "getScheduler" -> scheduler;
                    case "getOfflinePlayer" -> {
                        UUID id = (UUID) args[0];
                        var online = onlinePlayers.stream().filter(p -> p.getUniqueId().equals(id)).findFirst();
                        if (online.isPresent()) yield online.get();
                        yield proxy(org.bukkit.OfflinePlayer.class, (m, a) -> switch (m.getName()) {
                            case "getName" -> offlineNames.get(id);
                            case "getUniqueId" -> id;
                            default -> throw new AssertionError(m);
                        });
                    }
                    case "getOfflinePlayerIfCached" -> onlinePlayers.stream()
                            .filter(p -> p.getName().equalsIgnoreCase((String) args[0])).findFirst().orElse(null);
                    case "getOnlinePlayers" -> {
                        org.junit.jupiter.api.Assertions.assertEquals("Streak-Test-Server", Thread.currentThread().getName());
                        onlineSnapshots.incrementAndGet();
                        yield onlinePlayers;
                    }
                    default -> throw new AssertionError(method.getName());
                });
        Plugin plugin = proxy(Plugin.class,
                (method, args) -> switch (method.getName()) {
                    case "getConfig" -> config;
                    case "getLogger" -> logger;
                    case "getServer" -> server;
                    default -> throw new AssertionError(method.getName());
                });
        Connection instrumentedReader = wrap(Connection.class, reader, (method, args, value) -> {
            if (method.equals("prepareStatement")) {
                queries.incrementAndGet();
                return wrap(PreparedStatement.class, (PreparedStatement) value, (statementMethod, statementArgs, result) -> {
                    if (statementMethod.equals("executeQuery")) {
                        return wrap(ResultSet.class, (ResultSet) result, (resultMethod, resultArgs, next) -> {
                            if (resultMethod.equals("next") && Boolean.TRUE.equals(next)
                                    && rowsRead.incrementAndGet() > failAfterRows.get()) {
                                throw new SQLException("Injected reader failure");
                            }
                            return next;
                        });
                    }
                    return result;
                });
            }
            return value;
        });
        manager = new LoginStreakManager(plugin, writer, instrumentedReader, resolver, clock, timeoutMillis);
    }

    UUID insert(String name, int current, long lastClaim) throws Exception {
        UUID uuid = UUID.randomUUID();
        insert(uuid, name, current, current, lastClaim, 0, 1);
        return uuid;
    }

    void insert(UUID uuid, String name, int current, int highest, long lastClaim, int used, int cycle) throws Exception {
        try (var statement = writer.prepareStatement("INSERT INTO streaks VALUES (?,?,?,?,?,?,?,NULL)")) {
            statement.setString(1, uuid.toString());
            statement.setString(2, name);
            statement.setInt(3, current);
            statement.setInt(4, highest);
            statement.setLong(5, lastClaim);
            statement.setInt(6, used);
            statement.setInt(7, cycle);
            statement.executeUpdate();
        }
    }

    void execute(String sql) throws Exception {
        try (var statement = writer.createStatement()) {
            statement.execute(sql);
        }
    }

    void barrier() throws Exception {
        manager.findStreakByUuidAsync(new UUID(0, 0)).get(5, TimeUnit.SECONDS);
    }

    boolean checkpointReleased() throws Exception {
        try (var statement = writer.createStatement(); var result = statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
            return result.next() && result.getInt(1) == 0;
        }
    }

    @Override public void close() {
        try {
            manager.shutdown();
        } finally {
            serverExecutor.shutdownNow();
        }
    }

    Player onlinePlayer(UUID uuid, String name, String... permissions) {
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uuid;
                    case "getName" -> name;
                    case "getEffectivePermissions" -> {
                        var effective = new java.util.HashSet<org.bukkit.permissions.PermissionAttachmentInfo>();
                        for (String permission : permissions) {
                            effective.add(new org.bukkit.permissions.PermissionAttachmentInfo(
                                    (Player) proxy, permission, null, true));
                        }
                        yield effective;
                    }
                    default -> throw new AssertionError(method.getName());
                });
        onlinePlayers.add(player);
        return player;
    }

    static final class MutableClock extends Clock {
        private final AtomicLong millis = new AtomicLong(Instant.parse("2026-11-13T12:00:00Z").toEpochMilli());
        void advance(Duration duration) { millis.addAndGet(duration.toMillis()); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis()); }
        @Override public long millis() { return millis.get(); }
    }

    @FunctionalInterface
    private interface Interceptor {
        Object after(String method, Object[] args, Object value) throws Exception;
    }

    @SuppressWarnings("unchecked")
    private static <T> T wrap(Class<T> type, T delegate, Interceptor interceptor) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            try {
                return interceptor.after(method.getName(), args, method.invoke(delegate, args));
            } catch (InvocationTargetException ex) {
                throw ex.getCause();
            }
        });
    }
}
