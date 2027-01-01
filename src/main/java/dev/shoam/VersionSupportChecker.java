package dev.shoam;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.papermc.paper.ServerBuildInfo;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import io.papermc.paper.plugin.configuration.PluginMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public class VersionSupportChecker {

    private static final String VERSION_SUPPORT_URL =
            "https://raw.githubusercontent.com/shamgamer/ShamPlugin/refs/heads/master/versions.json";
    private static final Gson JSON = new Gson();

    private final JavaPlugin plugin;
    private final HttpClient httpClient;

    public VersionSupportChecker(JavaPlugin plugin) {
        this.plugin = plugin;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * Writes the server implementation/version and every dependency declared in
     * plugin.yml to the console. This is informational only; it never prevents
     * ShamPlugin from enabling.

     * @param debug whether to write detailed compatibility lookup diagnostics to the console
     */
    public void logStartupReport(boolean debug) {
        if (debug) {
            plugin.getLogger().info("Server version: " + Bukkit.getVersion());
            plugin.getLogger().info("Minecraft version: " + minecraftVersionId());
            plugin.getLogger().info("Bukkit API version: " + Bukkit.getBukkitVersion());
        }

        PluginMeta meta = plugin.getPluginMeta();
        Set<String> requiredDependencies = new LinkedHashSet<>(meta.getPluginDependencies());
        Set<String> optionalDependencies = new LinkedHashSet<>(meta.getPluginSoftDependencies());

        logDependencies("Required dependency", requiredDependencies, true);
        logDependencies("Optional dependency", optionalDependencies, false);
        if (plugin.getConfig().getBoolean("axrewards.login-streaks.reward-placeholders-enabled", false)
                && !plugin.getConfig().getBoolean("axrewards.login-streaks.enabled", true)) {
            plugin.getLogger().warning("Reward placeholders are unavailable: enable axrewards.login-streaks.enabled"
                    + " in config.yml and restart, or disable axrewards.login-streaks.reward-placeholders-enabled.");
        }

        checkMinecraftVersionSupport(debug);
    }

    private void checkMinecraftVersionSupport(boolean debug) {
        String pluginVersion = plugin.getPluginMeta().getVersion().split("\\s+", 2)[0];
        String minecraftVersion = minecraftVersionId();
        debug(debug, "Starting compatibility lookup: plugin version '" + plugin.getPluginMeta().getVersion()
                + "' -> '" + pluginVersion + "', Server version '" + Bukkit.getVersion()
                + "' -> Minecraft '" + minecraftVersion + "'.");

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            JsonObject remote = new JsonObject();
            try {
                debug(debug, "Requesting version support data from " + VERSION_SUPPORT_URL + ".");
                HttpRequest request = HttpRequest.newBuilder(URI.create(VERSION_SUPPORT_URL))
                        .timeout(Duration.ofSeconds(10))
                        .header("Accept", "application/json")
                        .header("User-Agent", "ShamPlugin-VersionSupportChecker")
                        .GET()
                        .build();
                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                debug(debug, "Version support request completed with HTTP " + response.statusCode() + ".");

                if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode());
                remote = JSON.fromJson(response.body(), JsonElement.class).getAsJsonObject();
            } catch (Exception e) {
                plugin.getLogger().warning("Could not retrieve ShamPlugin version support data: " + e.getMessage());
                debug(debug, "Compatibility lookup failed with " + e.getClass().getSimpleName() + ".");
            }
            try {
                JsonObject versions = supportData(remote, pluginVersion);
                if (versions != remote) debug(debug, "Using bundled compatibility data for " + pluginVersion + ".");
                if (!versions.isEmpty()) reportCompatibility(versions, pluginVersion, minecraftVersion, debug);
            } catch (IOException | RuntimeException e) {
                plugin.getLogger().warning("Could not read version support data: " + e.getMessage());
            }
        });
    }

    // A release can reach servers before its compatibility entry reaches the remote branch.
    static JsonObject supportData(JsonObject remote, String version) throws IOException {
        if (remote.has(version)) return remote;
        try (var stream = VersionSupportChecker.class.getResourceAsStream("/versions.json")) {
            if (stream == null) return remote;
            var bundled = JSON.fromJson(new InputStreamReader(stream, StandardCharsets.UTF_8), JsonObject.class);
            return bundled.has(version) ? bundled : remote;
        }
    }

    private String minecraftVersionId() {
        return ServerBuildInfo.buildInfo().minecraftVersionId();
    }

    private void reportCompatibility(JsonObject versions, String pluginVersion, String minecraftVersion, boolean debug) {
        reportMinecraftSupport(versions.get("SupportedMinecraftVersions"), minecraftVersion, debug);

        JsonElement supportElement = versions.get(pluginVersion);
        if (!(supportElement instanceof JsonObject support)) {
            debug(debug, "No versions.json entry exists for ShamPlugin " + pluginVersion + ".");
            warnUntested(pluginVersion, minecraftVersion);
            return;
        }

        if (containsVersion(support.get("broken"), minecraftVersion)) {
            debug(debug, "Minecraft " + minecraftVersion + " is listed under 'broken' for ShamPlugin " + pluginVersion + ".");
            plugin.getLogger().severe("ShamPlugin " + pluginVersion
                    + " is known to be BROKEN on Minecraft " + minecraftVersion + ".");
        } else if (!containsVersion(support.get("working"), minecraftVersion)) {
            debug(debug, "Minecraft " + minecraftVersion + " is in neither the 'working' nor 'broken' list for ShamPlugin "
                    + pluginVersion + ".");
            warnUntested(pluginVersion, minecraftVersion);
        } else {
            debug(debug, "Minecraft " + minecraftVersion + " is listed as working for ShamPlugin " + pluginVersion
                    + "; no compatibility warning will be sent.");
        }
        // A listed working version intentionally produces no compatibility message as there is no issue.
    }

    private void reportMinecraftSupport(JsonElement supportedVersions, String minecraftVersion, boolean debug) {
        if (containsVersion(supportedVersions, minecraftVersion)) {
            debug(debug, "Minecraft " + minecraftVersion + " is still receiving ShamPlugin updates.");
            return;
        }

        plugin.getLogger().warning("Minecraft " + minecraftVersion
                + " is no longer receiving ShamPlugin updates. Proceed with caution!");
        debug(debug, "Minecraft " + minecraftVersion + " is not listed in 'SupportedMinecraftVersions'.");
    }

    private void debug(boolean enabled, String message) {
        if (enabled) {
            plugin.getLogger().info("[Version Support Debug] " + message);
        }
    }

    private boolean containsVersion(JsonElement versions, String minecraftVersion) {
        if (!(versions instanceof JsonArray array)) {
            return false;
        }

        for (JsonElement version : array) {
            if (!version.isJsonPrimitive()) {
                continue;
            }
            if (matchesVersionRule(version.getAsString(), minecraftVersion)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Matches an exact Minecraft version or one of the compact rules accepted by
     * versions.json:
     * <ul>
     *     <li>{@code X+}: X and every newer version</li>
     *     <li>{@code X-}: X and every older version</li>
     *     <li>{@code X~Y}: every version from X through Y, inclusive</li>
     * </ul>
     * Versions are compared component by component, rather than as decimal
     * numbers, so for example {@code 26.1.10} is newer than {@code 26.1.2}.
     */
    private boolean matchesVersionRule(String rule, String minecraftVersion) {
        String normalizedRule = rule.trim();

        if (normalizedRule.endsWith("+")) {
            String minimumVersion = normalizedRule.substring(0, normalizedRule.length() - 1);
            return isNumericVersion(minecraftVersion) && isNumericVersion(minimumVersion)
                    && compareVersions(minecraftVersion, minimumVersion) >= 0;
        }

        if (normalizedRule.endsWith("-")) {
            String maximumVersion = normalizedRule.substring(0, normalizedRule.length() - 1);
            return isNumericVersion(minecraftVersion) && isNumericVersion(maximumVersion)
                    && compareVersions(minecraftVersion, maximumVersion) <= 0;
        }

        int rangeSeparator = normalizedRule.indexOf('~');
        if (rangeSeparator >= 0 && rangeSeparator == normalizedRule.lastIndexOf('~')) {
            String minimumVersion = normalizedRule.substring(0, rangeSeparator);
            String maximumVersion = normalizedRule.substring(rangeSeparator + 1);
            return isNumericVersion(minecraftVersion) && isNumericVersion(minimumVersion) && isNumericVersion(maximumVersion)
                    && compareVersions(minecraftVersion, minimumVersion) >= 0
                    && compareVersions(minecraftVersion, maximumVersion) <= 0;
        }

        return minecraftVersion.equals(normalizedRule);
    }

    private boolean isNumericVersion(String version) {
        return compareVersions(version, version) != Integer.MIN_VALUE;
    }

    /**
     * @return a negative value when {@code first} is older, zero when the
     * versions are equivalent, a positive value when {@code first} is newer,
     * or {@link Integer#MIN_VALUE} if either version is not numeric.
     */
    private int compareVersions(String first, String second) {
        String[] firstParts = first.split("\\.", -1);
        String[] secondParts = second.split("\\.", -1);

        int componentCount = Math.max(firstParts.length, secondParts.length);
        for (int index = 0; index < componentCount; index++) {
            Integer firstPart = versionComponent(firstParts, index);
            Integer secondPart = versionComponent(secondParts, index);
            if (firstPart == null || secondPart == null) {
                return Integer.MIN_VALUE;
            }

            int comparison = Integer.compare(firstPart, secondPart);
            if (comparison != 0) {
                return comparison;
            }
        }
        return 0;
    }

    private Integer versionComponent(String[] parts, int index) {
        if (index >= parts.length) {
            return 0;
        }

        try {
            return parts[index].isEmpty() ? null : Integer.parseInt(parts[index]);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private void warnUntested(String pluginVersion, String minecraftVersion) {
        plugin.getLogger().warning("ShamPlugin " + pluginVersion + " has not been tested on Minecraft "
                + minecraftVersion + ". Proceed with caution!");
    }

    private void logDependencies(String type, Set<String> dependencies, boolean required) {
        if (dependencies.isEmpty()) {
            plugin.getLogger().info("No " + (required ? "required" : "optional") + " dependencies declared in plugin.yml.");
            return;
        }

        for (String dependencyName : dependencies) {
            Plugin dependency = Bukkit.getPluginManager().getPlugin(dependencyName);
            if (dependency == null || !dependency.isEnabled()) {
                String status = dependency == null ? "not installed" : "installed but disabled (version "
                        + dependency.getPluginMeta().getVersion() + ")";
                String features = affectedFeatures(dependencyName);
                String message = type + " '" + dependencyName + "': " + status + "."
                        + (features.isEmpty() ? "" : " Affected features: " + features + ".")
                        + (required || !features.isEmpty() ? " " + (dependency == null ? "Install " : "Enable ")
                        + dependencyName + " and restart the server." : "");
                if (required || !features.isEmpty()) plugin.getLogger().warning(message);
                else plugin.getLogger().info(message);
                continue;
            }

            plugin.getLogger().info(type + " '" + dependencyName + "': installed and enabled"
                    + " (version " + dependency.getPluginMeta().getVersion() + ").");
        }
    }

    private String affectedFeatures(String dependency) {
        var config = plugin.getConfig();
        List<String> features = new ArrayList<>();
        if ((dependency.equals("PlaceholderAPI") || dependency.equals("AxRewards"))
                && config.getBoolean("axrewards.login-reminder.enabled", true)) features.add("login reward reminders");
        if (!config.getBoolean("axrewards.login-streaks.enabled", true)) return String.join(", ", features);
        if (dependency.equals("PlaceholderAPI")
                && config.getBoolean("axrewards.login-streaks.reward-placeholders-enabled", false)) features.add("reward placeholders (%shamplugin_reward_<type>%)");
        if (dependency.equals("LuckPerms")) features.add("offline grace permission overrides (using configured default grace)");
        if (dependency.equals("floodgate")) features.add("Bedrock identity/account-link support");
        return String.join(", ", features);
    }
}