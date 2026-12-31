package com.pauljang.towerDefense.bots;

import org.bukkit.ChatColor;
import org.bukkit.Material;

/** How well a practice bot plays. All levels pay normal prices and get no extra gold. */
public enum BotLevel {
    BEGINNER("Beginner", "BeginnerBot", ChatColor.GREEN, Material.WOODEN_SWORD,
            "New to the game.", "Builds and sends a bit of everything"),
    INTERMEDIATE("Intermediate", "IntermediateBot", ChatColor.YELLOW, Material.IRON_SWORD,
            "Knows the game.", "Builds against the mobs you send", "Sometimes makes a poor choice"),
    EXPERT("Expert", "ExpertBot", ChatColor.RED, Material.NETHERITE_SWORD,
            "Makes the most of its gold.", "Builds against the mobs you send", "Sends mobs your towers are weak against",
            "Replaces towers that don't help");

    private final String displayName;
    private final String playerName;
    private final ChatColor color;
    private final Material icon;
    private final String summary;
    private final String[] habits;

    BotLevel(String displayName, String playerName, ChatColor color, Material icon, String summary, String... habits) {
        this.displayName = displayName;
        this.playerName = playerName;
        this.color = color;
        this.icon = icon;
        this.summary = summary;
        this.habits = habits;
    }

    public String getDisplayName() { return displayName; }
    /** The name it has on the server. */
    public String getPlayerName() { return playerName; }
    public ChatColor getColor() { return color; }
    public Material getIcon() { return icon; }
    public String getSummary() { return summary; }
    public String[] getHabits() { return habits; }

    /** The level with this name in any case, or null. */
    public static BotLevel of(String name) {
        for (BotLevel level : values()) if (level.name().equalsIgnoreCase(name)) return level;
        return null;
    }
}
