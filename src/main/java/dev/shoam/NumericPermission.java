package dev.shoam;

import org.bukkit.entity.Player;

public final class NumericPermission {
    private NumericPermission() {}

    public static int highest(Player player, String prefix, int fallback) {
        int highest = -1;
        for (var entry : player.getEffectivePermissions()) {
            if (entry.getValue()) highest = Math.max(highest, parse(entry.getPermission(), prefix));
        }
        return highest < 0 ? fallback : highest;
    }

    public static int parse(String node, String prefix) {
        if (node == null || !node.regionMatches(true, 0, prefix, 0, prefix.length())) return -1;
        try {
            return Math.max(-1, Integer.parseInt(node, prefix.length(), node.length(), 10));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }
}