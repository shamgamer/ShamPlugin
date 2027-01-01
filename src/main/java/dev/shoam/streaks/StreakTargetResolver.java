package dev.shoam.streaks;

import static dev.shoam.streaks.AsyncBatchResolver.bounded;

import com.google.gson.JsonParser;
import org.bukkit.OfflinePlayer;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;

final class StreakTargetResolver {

    interface BedrockIdentityResolver {
        record Identity(UUID uuid, String username, UUID bedrockUuid, String bedrockUsername,
                        boolean unconfirmedUnlink) {
            Identity(UUID uuid, String username, UUID bedrockUuid, String bedrockUsername) {
                this(uuid, username, bedrockUuid, bedrockUsername, false);
            }
        }

        boolean hasUsernamePrefix(String input);

        List<Identity> findOnlineMatches(String input);

        Identity findOnlineIdentity(UUID serverUuid);

        CompletableFuture<Identity> resolveOffline(String input);

        CompletableFuture<Identity> resolveUuid(UUID uuid);
    }

    private static final Pattern JAVA_USERNAME = Pattern.compile("[A-Za-z0-9_]{3,16}");

    record Candidate(UUID uuid, String username, UUID bedrockUuid, String bedrockUsername,
                     boolean unconfirmedUnlink) {
        Candidate(UUID uuid, String username, UUID bedrockUuid, String bedrockUsername) {
            this(uuid, username, bedrockUuid, bedrockUsername, false);
        }
        Candidate(UUID uuid, String username) {
            this(uuid, username, null, null);
        }

        // Never reconcile an uncertain offline unlink, including in a subsequent set or claim.
        UUID reconciliationUuid() {
            return unconfirmedUnlink ? null : bedrockUuid;
        }
    }

    private record FloodgateResult(Candidate candidate, Throwable error) {
    }

    record IdentityResolution(Candidate candidate, Failure failure) {
    }

    enum Failure {
        DATABASE_MISS,
        PROFILE_MISS,
        INVALID_PROFILE_NAME,
        AMBIGUOUS_IDENTITY,
        FULL_BEDROCK_NAME_REQUIRED,
        IDENTITY_NAME_MISSING,
        IDENTITY_LOOKUP_FAILED
    }

    record Target(
            UUID uuid,
            String name,
            Player player,
            PlayerStreak streak,
            UUID bedrockUuid,
            String bedrockUsername,
            Failure failure,
            String input
    ) {
        boolean found() {
            return uuid != null;
        }
    }

    private StreakTargetResolver() {
    }

    static CompletableFuture<Target> resolve(JavaPlugin plugin,
                                             LoginStreakManager manager,
                                             String rawInput,
                                             boolean requireExistingStreak) {
        return resolve(plugin.getServer(), manager, manager.bedrockIdentityResolver(), rawInput,
                requireExistingStreak, task -> Bukkit.getScheduler().runTask(plugin, task));
    }

    static CompletableFuture<Target> resolve(Server server, LoginStreakManager manager,
                                             BedrockIdentityResolver bedrockResolver, String rawInput,
                                             boolean requireExistingStreak, Executor mainThread) {
        String input = rawInput == null ? "" : rawInput.trim();
        if (input.isEmpty()) {
            return CompletableFuture.completedFuture(failed(Failure.PROFILE_MISS, input));
        }

        UUID requestedUuid = parseUuid(input);
        if (requestedUuid != null) {
            BedrockIdentityResolver.Identity onlineIdentity = bedrockResolver == null
                    ? null : bedrockResolver.findOnlineIdentity(requestedUuid);
            if (onlineIdentity != null) {
                Candidate candidate = candidate(onlineIdentity);
                return resolveCandidate(manager, candidate, server.getPlayer(candidate.uuid()),
                        input, requireExistingStreak);
            }

            Player online = server.getPlayer(requestedUuid);
            String cachedName = online == null ? server.getOfflinePlayer(requestedUuid).getName() : online.getName();
            CompletableFuture<BedrockIdentityResolver.Identity> identityFuture = bedrockResolver == null
                    ? CompletableFuture.completedFuture(null)
                    : bounded(bedrockResolver.resolveUuid(requestedUuid));
            return identityFuture.handle((identity, throwable) -> {
                if (throwable != null) {
                    return CompletableFuture.completedFuture(failed(Failure.IDENTITY_LOOKUP_FAILED, input));
                }
                Candidate candidate = identity == null
                        ? new Candidate(requestedUuid, cachedName)
                        : candidate(identity, cachedName);
                return resolveEffective(server, manager, candidate, online, input, requireExistingStreak, mainThread);
            }).thenCompose(result -> result);
        }

        List<Candidate> onlineMatches = findOnlineMatches(server, bedrockResolver, input);
        if (onlineMatches.size() > 1) {
            return CompletableFuture.completedFuture(failed(Failure.AMBIGUOUS_IDENTITY, input));
        }
        Candidate onlineCandidate = onlineMatches.isEmpty() ? null : onlineMatches.getFirst();
        Player online = onlineCandidate == null ? null : server.getPlayer(onlineCandidate.uuid());
        boolean explicitBedrockName = bedrockResolver != null && bedrockResolver.hasUsernamePrefix(input);
        // The live server name is authoritative. Raw gamertag aliases still need collision checks.
        if (onlineCandidate != null && (onlineCandidate.bedrockUuid() == null
                || (online != null && matches(input, online.getName()))
                || explicitBedrockName || !isJavaUsername(input))) {
            return resolveCandidate(manager, onlineCandidate, online, input, requireExistingStreak);
        }
        if (explicitBedrockName && input.length() == 16) {
            return resolveFullLengthBedrockName(server, manager, bedrockResolver, input, requireExistingStreak, mainThread);
        }

        CompletableFuture<Candidate> javaCandidate = !explicitBedrockName && isJavaUsername(input)
                ? resolveJavaProfile(server, input, requireExistingStreak ? manager : null, mainThread)
                : CompletableFuture.completedFuture(null);
        CompletableFuture<FloodgateResult> floodgateCandidate = onlineCandidate == null
                ? resolveFloodgateCandidate(bedrockResolver, input)
                : CompletableFuture.completedFuture(new FloodgateResult(onlineCandidate, null));

        return javaCandidate.thenCombine(floodgateCandidate,
                (javaIdentity, floodgateResult) -> selectOfflineIdentity(
                        javaIdentity, floodgateResult.candidate(), floodgateResult.error(), explicitBedrockName))
                .thenCompose(result -> {
            if (result.failure() != null) {
                return CompletableFuture.completedFuture(failed(result.failure(), input));
            }
            if (result.candidate() == null) {
                return CompletableFuture.completedFuture(failed(isJavaUsername(input) || bedrockResolver != null
                        ? Failure.PROFILE_MISS : Failure.INVALID_PROFILE_NAME, input));
            }
            Candidate candidate = result.candidate();
            if (onlineCandidate == null && candidate.uuid().equals(candidate.bedrockUuid())) {
                // Xbox verifies the UUID. Use the server's name or its saved streak name when available.
                return CompletableFuture.supplyAsync(() -> server.getOfflinePlayer(candidate.uuid()).getName(), mainThread)
                        .thenCompose(knownName -> knownName != null && !knownName.isBlank()
                                ? resolveCandidate(manager, withBedrockName(candidate, knownName),
                                        null, input, requireExistingStreak)
                                : resolveCandidate(manager, candidate, null, input, requireExistingStreak, true));
            }
            return resolveEffective(server, manager, candidate, online, input, requireExistingStreak, mainThread);
        });
    }

    private static CompletableFuture<Target> resolveEffective(Server server, LoginStreakManager manager,
            Candidate candidate, Player online, String input, boolean existing, Executor main) {
        if (online != null || candidate.bedrockUuid() == null || candidate.uuid().equals(candidate.bedrockUuid()))
            return resolveCandidate(manager, candidate, online, input, existing);
        // An offline Bedrock account can be linked to a live Java session.
        return CompletableFuture.supplyAsync(() -> server.getPlayer(candidate.uuid()), main).thenCompose(player -> {
            Candidate current = player == null ? candidate : new Candidate(candidate.uuid(), player.getName(),
                    candidate.bedrockUuid(), candidate.bedrockUsername());
            return resolveCandidate(manager, current, player, input, existing);
        });
    }

    static String failureMessage(Target target) {
        return switch (target.failure()) {
            case DATABASE_MISS -> "§cNo streak record found for " + target.input() + ".";
            case PROFILE_MISS -> "§cNo player profile found for " + target.input() + ".";
            case INVALID_PROFILE_NAME -> "§cNo streak record found for " + target.input()
                    + ". Enter a UUID, Java player name, or Floodgate gamertag.";
            case AMBIGUOUS_IDENTITY -> "§cMore than one player matches " + target.input()
                    + ". Use a UUID or the Floodgate-prefixed name.";
            case FULL_BEDROCK_NAME_REQUIRED -> "§cThe server name " + target.input()
                    + " may be shortened. Use the Bedrock UUID or the full gamertag without the Floodgate prefix.";
            case IDENTITY_NAME_MISSING -> "§cNo known Bedrock name for " + target.input()
                    + ". Use the Floodgate-prefixed player name instead.";
            case IDENTITY_LOOKUP_FAILED -> "§cCould not safely resolve " + target.input()
                    + ". Check Floodgate and try again.";
        };
    }

    private static CompletableFuture<Target> resolveFullLengthBedrockName(
            Server server, LoginStreakManager manager, BedrockIdentityResolver resolver,
            String input, boolean requireExistingStreak, Executor mainThread) {
        OfflinePlayer cached = server.getOfflinePlayerIfCached(input);
        if (cached == null) {
            return CompletableFuture.completedFuture(failed(Failure.FULL_BEDROCK_NAME_REQUIRED, input));
        }

        try {
            String name = cached.getName();
            // A 16-character server name may have been truncated. Resolve a verified UUID only.
            return bounded(resolver.resolveUuid(cached.getUniqueId())).handle((identity, error) -> {
                if (error != null) {
                    return CompletableFuture.completedFuture(failed(Failure.IDENTITY_LOOKUP_FAILED, input));
                }
                if (identity == null) {
                    return CompletableFuture.completedFuture(failed(Failure.FULL_BEDROCK_NAME_REQUIRED, input));
                }
                return resolveEffective(server, manager, candidate(identity, name), null, input, requireExistingStreak, mainThread);
            }).thenCompose(result -> result);
        } catch (RuntimeException ex) {
            return CompletableFuture.completedFuture(failed(Failure.IDENTITY_LOOKUP_FAILED, input));
        }
    }

    private static CompletableFuture<FloodgateResult> resolveFloodgateCandidate(
            BedrockIdentityResolver resolver, String input) {
        if (resolver == null) {
            return CompletableFuture.completedFuture(new FloodgateResult(null, null));
        }

        try {
            return bounded(resolver.resolveOffline(input)).handle((identity, error) ->
                    new FloodgateResult(identity == null ? null : candidate(identity), error));
        } catch (Throwable throwable) {
            return CompletableFuture.completedFuture(new FloodgateResult(null, throwable));
        }
    }

    private static List<Candidate> findOnlineMatches(Server server,
                                                     BedrockIdentityResolver bedrockResolver,
                                                     String input) {
        Map<UUID, Candidate> matches = new LinkedHashMap<>();
        for (Player player : server.getOnlinePlayers()) {
            if (matches(input, player.getName())) {
                matches.put(player.getUniqueId(), new Candidate(player.getUniqueId(), player.getName()));
            }
        }
        if (bedrockResolver != null) {
            // A raw gamertag can alias another player's exact server name.
            boolean exactMatch = !matches.isEmpty();
            for (BedrockIdentityResolver.Identity identity : bedrockResolver.findOnlineMatches(input)) {
                if (exactMatch && !matches.containsKey(identity.uuid())) continue;
                matches.put(identity.uuid(), candidate(identity));
            }
        }
        return new ArrayList<>(matches.values());
    }

    static CompletableFuture<Candidate> resolveJavaProfile(Server server, String input,
                                                            LoginStreakManager history, Executor mainThread) {
        return offlineProfile(server, input).thenComposeAsync(profile -> profile == null
                ? CompletableFuture.completedFuture(null)
                : javaCandidate(server.getOfflinePlayer(profile.uuid()), profile.username(), history), mainThread);
    }

    static CompletableFuture<Candidate> offlineProfile(Server server, String input) {
        OfflinePlayer cached = server.getOfflinePlayerIfCached(input);
        // Paper's update can reuse the cached owner. Check Java accounts independently of the server cache.
        if (cached == null || cached.getUniqueId().version() != 4 || !isJavaUsername(input)) {
            return bounded(server.createProfile(input).update()).thenApply(profile ->
                    profile.getId() != null && matches(input, profile.getName())
                            ? new Candidate(profile.getId(), profile.getName()) : null);
        }
        UUID expected = cached.getUniqueId();
        var request = HttpRequest.newBuilder(URI.create("https://api.minecraftservices.com/minecraft/profile/lookup/name/" + input))
                .timeout(Duration.ofSeconds(10)).build();
        return bounded(Profiles.CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString()))
                .thenApply(response -> new Candidate(expected, verifiedName(input, expected, response.statusCode(), response.body())));
    }

    private static class Profiles {
        static final HttpClient CLIENT = HttpClient.newHttpClient();
    }

    static String verifiedName(String input, UUID expected, int status, String body) {
        if (status == 200) {
            var profile = JsonParser.parseString(body).getAsJsonObject();
            String name = profile.get("name").getAsString();
            if (matches(input, name) && expected.toString().replace("-", "").equalsIgnoreCase(profile.get("id").getAsString()))
                return name;
        }
        throw new IllegalStateException("Cannot verify ownership of " + input + ". Retry when the player is online.");
    }

    private static CompletableFuture<Candidate> javaCandidate(OfflinePlayer offline, String username,
                                                              LoginStreakManager history) {
        Candidate candidate = new Candidate(offline.getUniqueId(), username);
        if (offline.isOnline() || offline.hasPlayedBefore()) {
            return CompletableFuture.completedFuture(candidate);
        }
        return history == null ? CompletableFuture.completedFuture(null)
                : history.findStreakByUuidAsync(candidate.uuid()).thenApply(streak -> streak == null ? null : candidate);
    }

    static CompletableFuture<Target> resolveCandidate(LoginStreakManager manager,
                                                       Candidate candidate,
                                                       Player player,
                                                       String input,
                                                       boolean requireExistingStreak) {
        return resolveCandidate(manager, candidate, player, input, requireExistingStreak, false);
    }

    private static CompletableFuture<Target> resolveCandidate(LoginStreakManager manager, Candidate candidate,
                                                               Player player, String input, boolean requireExistingStreak,
                                                               boolean preferSavedName) {
        if (candidate.uuid().equals(candidate.bedrockUuid())
                && (candidate.username() == null || candidate.username().isBlank())) {
            return manager.findStreakByUuidAsync(candidate.uuid()).thenCompose(streak ->
                    streak == null || streak.username == null || streak.username.isBlank()
                            ? CompletableFuture.completedFuture(failed(Failure.IDENTITY_NAME_MISSING, input))
                            : resolveCandidate(manager, withBedrockName(candidate, streak.username),
                                    player, input, requireExistingStreak));
        }
        String verifiedName = preferSavedName ? null : candidate.username();
        return manager.beforeCommandRead(input, candidate.uuid())
                .thenCompose(ignored -> manager.findStreakByUuidAsync(candidate.uuid(), verifiedName,
                        candidate.reconciliationUuid(), candidate.unconfirmedUnlink()))
                .thenApply(streak -> {
                    if (requireExistingStreak && streak == null) {
                        return failed(Failure.DATABASE_MISS, input);
                    }
                    Candidate resolved = preferSavedName && streak != null && streak.username != null
                            && !streak.username.isBlank() ? withBedrockName(candidate, streak.username) : candidate;
                    String username = resolved.username() != null
                            ? resolved.username()
                            : streak != null ? streak.username : candidate.uuid().toString();
                    return found(resolved, username, player, streak, input);
                });
    }

    static IdentityResolution selectOfflineIdentity(Candidate javaIdentity,
                                                    Candidate bedrockIdentity,
                                                    Throwable floodgateError,
                                                    boolean explicitBedrockName) {
        if (floodgateError != null && (explicitBedrockName || javaIdentity == null)) {
            return new IdentityResolution(null, Failure.IDENTITY_LOOKUP_FAILED);
        }
        if (javaIdentity != null && bedrockIdentity != null
                && !javaIdentity.uuid().equals(bedrockIdentity.uuid())) {
            return new IdentityResolution(null, Failure.AMBIGUOUS_IDENTITY);
        }
        Candidate identity = explicitBedrockName ? bedrockIdentity
                : bedrockIdentity != null ? bedrockIdentity : javaIdentity;
        return new IdentityResolution(identity, null);
    }

    static UUID parseUuid(String input) {
        try {
            UUID uuid = UUID.fromString(input);
            return uuid.toString().equalsIgnoreCase(input) ? uuid : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static boolean matches(String input, String candidate) {
        return candidate != null && input.toLowerCase(Locale.ROOT).equals(candidate.toLowerCase(Locale.ROOT));
    }

    private static Candidate candidate(BedrockIdentityResolver.Identity identity) {
        return candidate(identity, null);
    }

    private static Candidate withBedrockName(Candidate candidate, String name) {
        return new Candidate(candidate.uuid(), name, candidate.bedrockUuid(), name, candidate.unconfirmedUnlink());
    }

    private static Candidate candidate(BedrockIdentityResolver.Identity identity, String cachedName) {
        String username = identity.username() == null ? cachedName : identity.username();
        String bedrockUsername = identity.bedrockUsername() == null ? cachedName : identity.bedrockUsername();
        return new Candidate(identity.uuid(), username, identity.bedrockUuid(), bedrockUsername, identity.unconfirmedUnlink());
    }

    private static boolean isJavaUsername(String input) {
        return JAVA_USERNAME.matcher(input).matches();
    }

    private static Target found(Candidate candidate, String name, Player player, PlayerStreak streak, String input) {
        return new Target(candidate.uuid(), name, player, streak, candidate.reconciliationUuid(),
                candidate.bedrockUsername(), null, input);
    }

    private static Target failed(Failure failure, String input) {
        return new Target(null, null, null, null, null, null, failure, input);
    }
}
