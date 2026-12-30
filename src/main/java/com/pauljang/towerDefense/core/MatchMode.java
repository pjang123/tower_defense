package com.pauljang.towerDefense.core;

/** The two kinds of multiplayer match. Each has a queue of its own. Blitz's numbers are in config.yml under blitz. */
public enum MatchMode {
    /** Short: more gold and EXP, and Armageddon begins by itself. */
    BLITZ("Blitz"),
    /** Long: Armageddon only begins when the players vote for it. Duels are Standard, and so is single player. */
    STANDARD("Standard");

    private final String displayName;

    MatchMode(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
