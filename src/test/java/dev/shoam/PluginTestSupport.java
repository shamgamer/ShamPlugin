package dev.shoam;

import net.kyori.adventure.text.Component;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.jetbrains.annotations.NotNull;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.AbstractSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.logging.Logger;

public final class PluginTestSupport {
    public static final String BUKKIT_STATE = "Bukkit test state";

    private PluginTestSupport() { }

    @SuppressWarnings("UnstableApiUsage") // Paper creates join events in production. Only fixtures construct them here.
    static PlayerJoinEvent joinEvent(Player player) {
        return new PlayerJoinEvent(player, (Component) null);
    }

    // Paper's forwarding command map supports map.remove, but its stream iterator cannot remove.
    static final class StreamIteratorMap<K, V> extends HashMap<K, V> {
        @Override public @NotNull Set<Map.Entry<K, V>> entrySet() {
            Set<Map.Entry<K, V>> entries = super.entrySet();
            return new AbstractSet<>() {
                @Override public @NotNull Iterator<Map.Entry<K, V>> iterator() { return entries.stream().iterator(); }
                @Override public int size() { return entries.size(); }
            };
        }
    }

    // Like the existing lifecycle tests, bypass Paper's plugin class loader only in fixtures.
    public static <T> T allocate(Class<T> type) throws Exception {
        Class<?> unsafeType = Class.forName("sun.misc.Unsafe");
        Field singleton = unsafeType.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        return type.cast(unsafeType.getMethod("allocateInstance", Class.class)
                .invoke(singleton.get(null), type));
    }

    static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) { type = type.getSuperclass(); }
        }
        throw new NoSuchFieldException(name);
    }

    static Object get(Object target, String name) throws Exception { return field(target.getClass(), name).get(target); }
    public static void set(Object target, String name, Object value) throws Exception { field(target.getClass(), name).set(target, value); }

    public static <T> T proxy(Class<T> type, BiFunction<Method, Object[], Object> handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (method.getDeclaringClass() != Object.class) return handler.apply(method, args);
            return switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> type.getSimpleName() + " test proxy";
                default -> throw new AssertionError(method);
            };
        }));
    }

    static TestPlugin plugin(Path directory) throws Exception {
        TestPlugin plugin = allocate(TestPlugin.class);
        var description = new PluginDescriptionFile("ShamPlugin", "27.1.0", "dev.shoam.Manager");
        set(plugin, "pluginMeta", description);
        set(plugin, "description", description);
        set(plugin, "dataFolder", directory.toFile());
        set(plugin, "newConfig", new YamlConfiguration());
        set(plugin, "isEnabled", true);
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        set(plugin, "logger", logger);
        set(plugin, "leaderboardCommands", new HashMap<>());
        plugin.commands = new HashMap<>();
        return plugin;
    }

    static final class TestPlugin extends Manager {
        Map<String, PluginCommand> commands;
        @Override public void saveDefaultConfig() { }
        @Override public @NotNull PluginCommand getCommand(@NotNull String name) {
            return commands.computeIfAbsent(name, key -> {
                try {
                    var constructor = PluginCommand.class.getDeclaredConstructor(String.class, Plugin.class);
                    constructor.setAccessible(true);
                    return constructor.newInstance(key, this);
                } catch (Exception e) { throw new AssertionError(e); }
            });
        }
    }
}