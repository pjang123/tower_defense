package com.pauljang.towerDefense.core;

import org.bukkit.Bukkit;

/**
 * The clock for all match gameplay (cooldowns, status effects, match length), counted in server ticks.
 *
 * <p>Ticks stay in step with the rest of the simulation when the server lags or runs faster than normal
 * ({@code /tick rate}, {@code /tick sprint}); wall-clock time does not. Values restart from 0 with the
 * server, so never compare them across restarts. Use wall-clock time for anything outside a match.
 */
public final class GameClock {

    public static final long TICKS_PER_SECOND = 20L;

    private GameClock() {}

    /** The current server tick. */
    public static long now() {
        return Bukkit.getCurrentTick();
    }

    /** Converts seconds to ticks. */
    public static long seconds(long seconds) {
        return seconds * TICKS_PER_SECOND;
    }

    /** Converts a remaining tick count to whole seconds for display, rounding up. */
    public static long toSecondsCeil(long ticks) {
        return (ticks + TICKS_PER_SECOND - 1) / TICKS_PER_SECOND;
    }
}
