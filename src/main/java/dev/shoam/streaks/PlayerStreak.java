package dev.shoam.streaks;

import java.util.UUID;

public class PlayerStreak {

    public UUID uuid;
    public String username;

    public int current;
    public int highest;

    public long lastClaim;

    public int graceUsed;
    public long graceWeek;
    Integer claimGrace; // Older rows and journals have no permission snapshot.

    int graceOr(int fallback) {
        return claimGrace == null ? fallback : claimGrace;
    }

    public PlayerStreak(UUID uuid, String username, int current, int highest, long lastClaim,
                        int graceUsed, long graceWeek) {
        this.uuid = uuid;
        this.username = username;
        this.current = current;
        this.highest = highest;
        this.lastClaim = lastClaim;
        this.graceUsed = graceUsed;
        this.graceWeek = graceWeek;
    }

    public PlayerStreak copy() {
        PlayerStreak copy = new PlayerStreak(uuid, username, current, highest, lastClaim, graceUsed, graceWeek);
        copy.claimGrace = claimGrace;
        return copy;
    }

}