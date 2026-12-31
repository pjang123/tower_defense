package com.pauljang.towerDefense.bots;

import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.core.GameManager;
import com.pauljang.towerDefense.core.GameState;
import com.pauljang.towerDefense.core.Match;
import com.pauljang.towerDefense.core.MatchMode;
import com.pauljang.towerDefense.core.QueueManager;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;

/**
 * An opponent to practise against. It comes for one match when a player chooses it in the Open Games menu. An admin
 * can also add it with {@code /td addbot}: then it waits in the lobby, joins the multiplayer queue a person is in and
 * comes back afterwards. It pays the same prices and clicks the same menus as everyone else. What it buys is decided
 * by a {@link Brain}.
 */
public class PracticeBot {

    private static final int RESULTS_SECONDS = 5; // how long it looks at the results of a match

    private final TowerDefense plugin;
    private Bot bot; // null while there is none
    private int tick;

    public PracticeBot(TowerDefense plugin) {
        this.plugin = plugin;
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    public boolean isHere() {
        return bot != null;
    }

    public boolean isBot(UUID id) {
        return bot != null && bot.body.id.equals(id);
    }

    /** True if at least one of these players is a person. */
    public boolean anyPerson(Collection<UUID> ids) {
        return ids.stream().anyMatch(id -> !isBot(id));
    }

    /** The level of the bot that is here, or null. */
    public BotLevel getLevel() {
        return bot == null ? null : bot.level;
    }

    /** True while it is choosing a map or in a match that isn't over. */
    public boolean isPlaying() {
        if (bot == null) return false;
        Match match = plugin.getGameManager().getPlayerMatch(bot.body.id);
        return plugin.getQueueManager().getSession(bot.body.id) != null || match != null && match.getCurrentState() != GameState.ENDED
                || bot.oneMatch && match == null; // its world is still being made
    }

    /** Puts a bot of this level in the lobby, in place of one of another level. Returns false if it is there already. */
    public boolean add(BotLevel level) throws ReflectiveOperationException {
        if (bot != null && bot.level == level && !bot.oneMatch) return false;
        come(level, false);
        return true;
    }

    /** Gets a bot of this level for a match that is about to begin. It leaves afterwards, unless an admin added it. */
    public Player addForMatch(BotLevel level) throws ReflectiveOperationException {
        come(level, bot == null || bot.oneMatch);
        return bot.body.player();
    }

    private void come(BotLevel level, boolean oneMatch) throws ReflectiveOperationException {
        if (bot != null && bot.level != level) remove();
        if (bot == null) bot = new Bot(new FakePlayer(level.getPlayerName()), level);
        bot.oneMatch = oneMatch;
    }

    /** Takes the bot off the server. Returns false if it wasn't there. */
    public boolean remove() {
        if (bot == null) return false;
        try {
            if (bot.body.player() != null) bot.body.remove();
        } catch (ReflectiveOperationException e) {
            plugin.getLogger().log(Level.WARNING, "Could not remove " + bot.body.name, e);
        }
        bot = null; // last, because leaving the match or queue still has to know it is a bot
        return true;
    }

    private void tick() {
        tick++;
        if (bot == null) return;
        if (bot.body.player() == null) { // kicked
            bot = null;
            return;
        }
        try {
            bot.body.tick();
            bot.tick();
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE, bot.body.name + " stopped working and was removed", e);
            remove();
        }
    }

    private final class Bot {
        private final FakePlayer body;
        private final BotLevel level;
        private final GameManager game = plugin.getGameManager();
        private boolean oneMatch; // came for one match and leaves after it
        private Match current;
        private Brain brain;      // for the current match
        private int nextThought;
        private int leaveAt;      // when it goes back to the lobby after a match, 0 if not decided

        private Bot(FakePlayer body, BotLevel level) {
            this.body = body;
            this.level = level;
        }

        private void tick() {
            Player player = body.player();
            if (player.isDead()) {
                player.spigot().respawn();
                return;
            }
            Match match = game.getPlayerMatch(body.id);
            boolean everySecond = tick % 20 == 0;
            if (match == null) {
                current = null;
                brain = null;
                leaveAt = 0;
                if (!oneMatch) {
                    if (everySecond) followPeople(player);
                } else if (plugin.getQueueManager().canStart()) { // its match is over, or was cancelled
                    remove();
                }
                return;
            }
            if (match.getCurrentState() == GameState.ENDED) {
                if (leaveAt == 0) leaveAt = tick + RESULTS_SECONDS * 20;
                else if (tick >= leaveAt) game.returnToLobbyFromMatch(player);
                return;
            }
            if (everySecond && match.getPlayers().stream().noneMatch(id -> !isBot(id) && Bukkit.getPlayer(id) != null && game.getPlayerMatch(id) == match)) {
                game.endMatch(match); // no people left to play against
                return;
            }
            if (match.getCurrentState() != GameState.ACTIVE || player.getWorld() != match.getWorld()) return;
            String arena = match.getPlayerArenas().getOrDefault(body.id, "1");
            if (match != current) {
                current = match;
                brain = level == BotLevel.BEGINNER ? new BeginnerBrain(plugin, body, match, arena)
                        : new SmartBrain(plugin, body, match, arena, level);
            }
            body.act(plugin, match, arena, tick);
            if (everySecond) agreeOnArmageddon(player, match);
            if (tick < nextThought) return;
            nextThought = tick + brain.pause();
            try {
                brain.think(player, tick);
            } finally {
                player.closeInventory();
            }
        }

        // --- Lobby ---

        /** Goes where people go: accepts a duel, or waits in the queue someone is in. */
        private void followPeople(Player player) {
            if (game.isChallenged(body.id)) {
                game.acceptChallenge(player);
                return;
            }
            QueueManager queue = plugin.getQueueManager();
            if (queue.getSession(body.id) != null) return;
            MatchMode mine = null, wanted = null;
            for (MatchMode mode : MatchMode.values()) {
                List<UUID> waiting = queue.getQueued(mode);
                if (waiting.contains(body.id)) mine = mode;
                if (anyPerson(waiting) && (wanted == null || mine == mode)) wanted = mode;
            }
            if (wanted == mine) return;
            if (wanted == null) queue.leaveQueues(body.id);
            else queue.toggleMultiplayerQueue(player, wanted);
        }

        // --- Match ---

        /** Votes for Armageddon when a person has, so the bot never decides it and never blocks it. */
        private void agreeOnArmageddon(Player player, Match match) {
            if (match.isArmageddonActive()) return;
            boolean wanted = !match.getArmageddonVotes().isEmpty() && anyPerson(match.getArmageddonVotes());
            if (wanted != match.getArmageddonVotes().contains(body.id)) game.setArmageddonVote(player, wanted);
        }
    }
}
