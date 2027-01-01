package dev.shoam;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import dev.shoam.streaks.StreakCommands;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreakLeaderboardCommandConfigTest {

    @Test
    void resourceDefaultsConfigureBothNamesAndAliases() throws Exception {
        FileConfiguration config = loadResource("config.yml");

        assertEquals("streaktop", Manager.configuredLeaderboardName(config, "streaktop", "fallback"));
        assertEquals("higheststreaktop", Manager.configuredLeaderboardName(config, "higheststreaktop", "fallback"));
        assertEquals(List.of("st"), aliases(config, "streaktop", "streaktop", List.of("streaktop", "higheststreaktop"), Set.of()));
        assertEquals(List.of("hst"), aliases(config, "higheststreaktop", "higheststreaktop", List.of("streaktop", "higheststreaktop"), Set.of()));
    }

    @Test
    void adminNamesAndAliasesAreNormalizedAndDeduplicated() {
        YamlConfiguration config = new YamlConfiguration();
        config.set(streaktopSetting("command"), "/MyTop");
        config.set(streaktopSetting("aliases"), List.of("/Top", "t", "TOP", "higheststreaktop", "bad alias"));

        assertEquals("mytop", Manager.configuredLeaderboardName(config, "streaktop", "streaktop"));
        assertEquals(List.of("top", "t"), aliases(config, "streaktop", "mytop",
                List.of("mytop", "higheststreaktop"), Set.of()));
    }

    @Test
    void emptyAliasesDisableDefaultsAndMissingSettingsKeepLegacyDefaults() {
        YamlConfiguration config = new YamlConfiguration();
        config.set(streaktopSetting("aliases"), List.of());

        assertEquals("higheststreaktop", Manager.configuredLeaderboardName(config, "higheststreaktop", "higheststreaktop"));
        assertEquals(List.of(), aliases(config, "streaktop", "streaktop", List.of("streaktop", "higheststreaktop"), Set.of()));
        assertEquals(List.of("hst"), aliases(config, "higheststreaktop", "higheststreaktop",
                List.of("streaktop", "higheststreaktop"), Set.of()));
    }

    @Test
    void invalidNamesFallBackAndAliasesCannotShadowCommandsOrExistingLabels() {
        YamlConfiguration config = new YamlConfiguration();
        config.set(streaktopSetting("command"), "two words");
        config.set(streaktopSetting("aliases"), List.of("top", "higheststreaktop", "taken", "top"));

        assertEquals("streaktop", Manager.configuredLeaderboardName(config, "streaktop", "streaktop"));
        assertNull(Manager.normalizeCommandLabel("two words"));
        assertEquals(List.of("top"), aliases(config, "streaktop", "streaktop",
                List.of("streaktop", "higheststreaktop"), Set.of("taken")));
    }

    @Test
    void pluginDescriptorLeavesLeaderboardLabelsForRuntimeRegistration() throws Exception {
        FileConfiguration plugin = loadResource("plugin.yml");

        assertTrue(plugin.contains("commands.streak"));
        assertFalse(plugin.contains("commands.streaktop"));
        assertFalse(plugin.contains("commands.higheststreaktop"));
        assertTrue(plugin.getStringList("softdepend").contains("floodgate"));
    }

    @Test
    void generatedCommandsKeepAliasesPermissionAndLeaderboardSelection() {
        RecordingStreakCommands handler = new RecordingStreakCommands();
        Command current = Manager.createLeaderboardCommand("currenttop", List.of("ct"), false, handler);
        Command highest = Manager.createLeaderboardCommand("besttop", List.of("bt"), true, handler);

        assertEquals("currenttop", current.getName());
        assertEquals(List.of("ct"), current.getAliases());
        assertEquals("shamplugin.streak", current.getPermission());
        assertTrue(current.execute(sender(true, new ArrayList<>()), "ct", new String[0]));
        assertEquals(Boolean.FALSE, handler.highest);

        assertEquals("besttop", highest.getName());
        assertEquals(List.of("bt"), highest.getAliases());
        assertTrue(highest.execute(sender(true, new ArrayList<>()), "bt", new String[0]));
        assertEquals(Boolean.TRUE, handler.highest);

        handler.highest = null;
        List<String> messages = new ArrayList<>();
        assertTrue(current.execute(sender(false, messages), "ct", new String[0]));
        assertNull(handler.highest);
        assertEquals(List.of("You do not have permission to use this command."), messages);
    }

    private CommandSender sender(boolean hasStreakPermission, List<String> messages) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> hasStreakPermission;
                    case "sendMessage" -> {
                        if (args != null) {
                            for (Object argument : args) {
                                if (argument instanceof String message) {
                                    messages.add(message);
                                } else if (argument instanceof Component component) {
                                    messages.add(PlainTextComponentSerializer.plainText().serialize(component));
                                }
                            }
                        }
                        yield null;
                    }
                    case "getName", "toString" -> "test-sender";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> method.getReturnType() == boolean.class ? false
                            : method.getReturnType() == int.class ? 0 : null;
                });
    }

    private static List<String> aliases(FileConfiguration config, String key, String name,
                                        List<String> commandNames, Set<String> registeredLabels) {
        return Manager.configuredLeaderboardAliases(config, key, key.equals("streaktop") ? "st" : "hst",
                name, commandNames, registeredLabels::contains);
    }

    private static String streaktopSetting(String setting) {
        return "axrewards.login-streaks.commands.streaktop." + setting;
    }

    private FileConfiguration loadResource(String resource) throws Exception {
        InputStream input = getClass().getClassLoader().getResourceAsStream(resource);
        assertNotNull(input, "Missing test resource: " + resource);
        try (input; Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            return YamlConfiguration.loadConfiguration(reader);
        }
    }

    private static final class RecordingStreakCommands extends StreakCommands {
        private Boolean highest;

        private RecordingStreakCommands() {
            super(null, null);
        }

        @Override
        public boolean handleLeaderboard(@NotNull CommandSender sender, boolean highest) {
            this.highest = highest;
            return true;
        }
    }
}