package dev.shoam.streaks;

import dev.shoam.streaks.StreakTargetResolver.BedrockIdentityResolver;
import org.geysermc.floodgate.api.FloodgateApi;
import org.geysermc.floodgate.api.link.PlayerLink;
import org.geysermc.floodgate.api.player.FloodgatePlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class FloodgateIdentityResolver implements BedrockIdentityResolver {

    private final FloodgateApi api;

    FloodgateIdentityResolver(FloodgateApi api) {
        this.api = api;
    }

    @SuppressWarnings("unused") // LoginStreakManager loads this factory reflectively when Floodgate is enabled.
    static BedrockIdentityResolver create() {
        FloodgateApi api = FloodgateApi.getInstance();
        return api == null ? null : new FloodgateIdentityResolver(api);
    }

    private String usernamePrefix() {
        String prefix = api.getPlayerPrefix();
        return prefix == null ? "" : prefix;
    }

    @Override
    public boolean hasUsernamePrefix(String input) {
        String prefix = usernamePrefix();
        return !prefix.isEmpty() && input.regionMatches(true, 0, prefix, 0, prefix.length())
                && input.length() > prefix.length();
    }

    @Override
    public List<Identity> findOnlineMatches(String input) {
        List<Identity> matches = new ArrayList<>();
        for (FloodgatePlayer player : api.getPlayers()) {
            if (matches(input, player.getUsername())
                    || matches(input, usernamePrefix() + player.getUsername())
                    || matches(input, player.getJavaUsername())
                    || matches(input, player.getCorrectUsername())) {
                matches.add(identity(player));
            }
        }
        return matches;
    }

    @Override
    public Identity findOnlineIdentity(UUID serverUuid) {
        for (FloodgatePlayer player : api.getPlayers()) {
            if (serverUuid.equals(player.getCorrectUniqueId())
                    || serverUuid.equals(player.getJavaUniqueId())) {
                return identity(player);
            }
        }
        return null;
    }

    @Override
    public CompletableFuture<Identity> resolveOffline(String input) {
        String prefix = usernamePrefix();
        String serverName = hasUsernamePrefix(input) ? input.substring(prefix.length()) : input;
        // Xbox gamertags contain spaces; Floodgate server names may replace them with underscores.
        String gamertag = serverName.replace('_', ' ');
        if (gamertag.isBlank()) {
            return CompletableFuture.completedFuture(null);
        }

        return api.getUuidFor(gamertag).thenCompose(bedrockUuid -> {
            if (bedrockUuid == null) {
                return CompletableFuture.completedFuture(null);
            }

            return resolveBedrockUuid(bedrockUuid,
                    prefix + serverName.substring(0, Math.min(serverName.length(), 16 - prefix.length())));
        });
    }

    @Override
    public CompletableFuture<Identity> resolveUuid(UUID uuid) {
        Identity online = findOnlineIdentity(uuid);
        if (online != null) {
            return CompletableFuture.completedFuture(online);
        }

        if (!api.isFloodgateId(uuid)) {
            return CompletableFuture.completedFuture(null);
        }

        return resolveBedrockUuid(uuid, null);
    }

    private CompletableFuture<Identity> resolveBedrockUuid(UUID bedrockUuid, String bedrockUsername) {
        PlayerLink playerLink = api.getPlayerLink();
        if (playerLink == null) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "Floodgate cannot check whether this Bedrock account is linked."));
        }
        if (!playerLink.isEnabled()) {
            return CompletableFuture.completedFuture(new Identity(bedrockUuid, bedrockUsername, bedrockUuid, bedrockUsername));
        }

        return playerLink.getLinkedPlayer(bedrockUuid).thenApply(linkedPlayer -> {
            if (linkedPlayer != null) {
                return new Identity(linkedPlayer.getJavaUniqueId(), linkedPlayer.getJavaUsername(),
                        bedrockUuid, bedrockUsername);
            }
            // Floodgate global linking also returns null for some failed HTTP requests.
            return new Identity(bedrockUuid, bedrockUsername, bedrockUuid, bedrockUsername, true);
        });
    }

    private Identity identity(FloodgatePlayer player) {
        String bedrockUsername = player.getJavaUsername();
        return new Identity(player.getCorrectUniqueId(), player.getCorrectUsername(),
                player.getJavaUniqueId(), bedrockUsername);
    }

    private boolean matches(String input, String candidate) {
        return candidate != null && input.toLowerCase(Locale.ROOT).equals(candidate.toLowerCase(Locale.ROOT));
    }
}
