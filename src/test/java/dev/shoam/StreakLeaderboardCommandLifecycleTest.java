package dev.shoam;

import dev.shoam.streaks.StreakCommands;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.command.CommandSender;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.shoam.PluginTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock(BUKKIT_STATE)
class StreakLeaderboardCommandLifecycleTest {
    @TempDir Path directory;
    private Object previousManager;

    @BeforeEach void saveManager() throws Exception { previousManager = field(Manager.class, "instance").get(null); }
    @AfterEach void restoreManager() throws Exception { field(Manager.class, "instance").set(null, previousManager); }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void disableRemovesEveryLabelAndReenableUsesFreshHandlers(boolean rename) throws Exception {
        var fixture = new Fixture(directory);
        var oldHandler = new RecordingHandler();
        fixture.register(oldHandler, "streaktop", "higheststreaktop");
        Command oldCurrent = fixture.known.get("streaktop");
        Command oldHighest = fixture.known.get("higheststreaktop");
        assertEquals(8, fixture.known.size());
        assertTrue(oldCurrent.isRegistered());
        assertTrue(oldHighest.isRegistered());

        fixture.plugin.onDisable();
        fixture.plugin.onDisable(); // Cleanup must be safe to repeat.
        assertTrue(fixture.known.isEmpty());
        assertFalse(oldCurrent.isRegistered());
        assertFalse(oldHighest.isRegistered());

        String currentName = rename ? "currenttop" : "streaktop";
        String highestName = rename ? "besttop" : "higheststreaktop";
        var newHandler = new RecordingHandler();
        fixture.register(newHandler, currentName, highestName);
        assertEquals("/" + currentName, fixture.plugin.leaderboardHelp(new String("streaktop")));
        assertEquals("/" + highestName, fixture.plugin.leaderboardHelp("higheststreaktop"));
        Command newCurrent = fixture.known.get(currentName);
        Command newHighest = fixture.known.get(highestName);
        assertNotSame(oldCurrent, newCurrent);
        assertNotSame(oldHighest, newHighest);
        assertSame(newCurrent, fixture.known.get("st"));
        assertSame(newCurrent, fixture.known.get("shamplugin:" + currentName));
        assertSame(newCurrent, fixture.known.get("shamplugin:st"));
        assertSame(newHighest, fixture.known.get("hst"));
        assertSame(newHighest, fixture.known.get("shamplugin:" + highestName));
        assertSame(newHighest, fixture.known.get("shamplugin:hst"));
        if (rename) {
            assertNull(fixture.known.get("streaktop"));
            assertNull(fixture.known.get("shamplugin:streaktop"));
            assertNull(fixture.known.get("higheststreaktop"));
            assertNull(fixture.known.get("shamplugin:higheststreaktop"));
        }
        newCurrent.execute(sender(), currentName, new String[0]);
        newHighest.execute(sender(), highestName, new String[0]);
        assertEquals(List.of(false, true), newHandler.calls);
        assertTrue(oldHandler.calls.isEmpty());
        fixture.plugin.onDisable();
        assertTrue(fixture.known.isEmpty());
    }

    @Test
    void disablePreservesLabelsReplacedByOtherPlugins() throws Exception {
        var fixture = new Fixture(directory);
        fixture.register(new RecordingHandler(), "streaktop", "higheststreaktop");
        Command owned = fixture.known.get("streaktop");
        Command replacement = Manager.createLeaderboardCommand("other", List.of(), false, new RecordingHandler());
        fixture.known.put("streaktop", replacement);
        assertNull(fixture.plugin.leaderboardHelp("streaktop"));
        fixture.known.put("st", replacement);
        fixture.known.put("shamplugin:st", replacement);
        fixture.known.put("unrelated", replacement);
        // Also remove unexpected labels that still point to our instance.
        fixture.known.put("extra-alias", owned);

        fixture.plugin.onDisable();

        assertEquals(Map.of("streaktop", replacement, "st", replacement,
                "shamplugin:st", replacement, "unrelated", replacement), fixture.known);
        assertFalse(owned.isRegistered());
    }

    private static CommandSender sender() {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (proxy, method, args) -> {
                    if (method.getName().equals("hasPermission")) return true;
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    private static final class RecordingHandler extends StreakCommands {
        final List<Boolean> calls = new java.util.ArrayList<>();
        RecordingHandler() { super(null, null); }
        @Override public boolean handleLeaderboard(@NotNull CommandSender sender, boolean highest) {
            calls.add(highest);
            return true;
        }
    }

    private static final class Fixture {
        final Manager plugin;
        final Map<String, Command> known = new PluginTestSupport.StreamIteratorMap<>();
        final CommandMap commandMap;
        final Method register;

        Fixture(Path directory) throws Exception {
            plugin = plugin(directory);
            commandMap = (CommandMap) Proxy.newProxyInstance(CommandMap.class.getClassLoader(),
                    new Class<?>[]{CommandMap.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getCommand" -> known.get((String) args[0]);
                        case "getKnownCommands" -> known;
                        case "register" -> {
                            String prefix = (String) args[0];
                            Command command = (Command) args[1];
                            known.put(command.getName(), command);
                            known.put(prefix + ":" + command.getName(), command);
                            for (String alias : command.getAliases()) {
                                known.put(alias, command);
                                known.put(prefix + ":" + alias, command);
                            }
                            command.register((CommandMap) proxy);
                            yield true;
                        }
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
            register = Manager.class.getDeclaredMethod("registerLeaderboardCommand", CommandMap.class,
                    StreakCommands.class, String.class, String.class, String.class, boolean.class, List.class);
            register.setAccessible(true);
        }

        void register(StreakCommands handler, String currentName, String highestName) throws Exception {
            List<String> names = List.of(currentName, highestName);
            register.invoke(plugin, commandMap, handler, "streaktop", currentName, "st", false, names);
            register.invoke(plugin, commandMap, handler, "higheststreaktop", highestName, "hst", true, names);
        }

    }
}