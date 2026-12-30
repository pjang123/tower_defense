package com.pauljang.towerDefense.core;

import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.data.MapManager;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.scheduler.BukkitRunnable;

import java.util.*;

public class QueueManager {
    private final TowerDefense plugin;
    private final List<UUID> singlePlayerQueue = new ArrayList<>();
    // Everyone waiting for a multiplayer match, first come first served.
    private final List<UUID> multiplayerQueue = new ArrayList<>();
    // Seconds until the match vote starts. At 0 it starts as soon as there are two players and room for a match.
    private int secondsLeft;
    private BukkitRunnable countdown;
    // Players who already added time to this countdown, so leaving and rejoining can't stretch it.
    private final Set<UUID> addedTime = new HashSet<>();
    // Players whose current vote or match came from the queue, to put them back if it is cancelled.
    private final Set<UUID> cameFromQueue = new HashSet<>();

    private final Map<UUID, VotingSession> activeVotes = new HashMap<>();
    // Single-player players who have won a map vote and are picking a difficulty before the match starts.
    private final Map<UUID, MapManager.MapData> pendingDifficulty = new HashMap<>();

    public QueueManager(TowerDefense plugin) {
        this.plugin = plugin;
    }

    /** The most players one multiplayer match can have. A queue this long starts without waiting. */
    public int getMaxPlayers() {
        return Math.max(2, plugin.getConfig().getInt("game.multiplayer-max-players", 8));
    }

    /** Seconds the first player waits for others to join. */
    public int getWaitSeconds() {
        return Math.max(0, plugin.getConfig().getInt("game.queue-wait-seconds", 30));
    }

    private int getExtraSeconds() {
        return Math.max(0, plugin.getConfig().getInt("game.queue-extra-seconds", 10));
    }

    public int getQueuedCount() {
        return multiplayerQueue.size();
    }

    /** Seconds until the multiplayer vote starts. Only means something while someone is queued. */
    public int getSecondsLeft() {
        return secondsLeft;
    }

    /** Tells a player who is already being placed into a game that they can't queue. */
    private boolean cannotQueue(Player player) {
        UUID uuid = player.getUniqueId();

        // Once map voting has begun the player has been pulled out of the queue and is about to be
        // teleported into a match world — don't let them re-queue and end up double-booked.
        if (activeVotes.containsKey(uuid)) {
            player.sendMessage(ChatColor.RED + "You're already being placed into a game! Please wait for the map vote to finish.");
            return true;
        }
        if (plugin.getGameManager().getPlayerMatch(uuid) != null) {
            player.sendMessage(ChatColor.RED + "You're already in a game. Use /td forfeit to leave first.");
            return true;
        }
        return false;
    }

    /** Takes a player out of every queue. Returns true if they were in one. */
    public boolean leaveQueues(UUID uuid) {
        boolean left = singlePlayerQueue.remove(uuid);
        left |= multiplayerQueue.remove(uuid);
        if (multiplayerQueue.isEmpty()) stopCountdown();
        return left;
    }

    public void toggleSinglePlayerQueue(Player player) {
        if (cannotQueue(player)) return;
        UUID uuid = player.getUniqueId();
        if (singlePlayerQueue.remove(uuid)) {
            player.sendMessage(ChatColor.YELLOW + "You left the Single Player queue.");
            return;
        }
        leaveQueues(uuid);
        removeVoteItem(player); // leaving MP for SP: drop the MP vote item
        singlePlayerQueue.add(uuid);
        player.sendMessage(ChatColor.GREEN + "You joined the Single Player queue!");
        plugin.getLogger().info(player.getName() + " joined Single Player queue. Queue size: " + singlePlayerQueue.size());
        checkQueues();
        tellIfWaiting(player);
    }

    /** Joins or leaves the multiplayer queue. */
    public void toggleMultiplayerQueue(Player player) {
        if (cannotQueue(player)) return;
        UUID uuid = player.getUniqueId();
        if (multiplayerQueue.contains(uuid)) {
            leaveQueues(uuid);
            removeVoteItem(player);
            player.sendMessage(ChatColor.YELLOW + "You left the Multiplayer queue.");
            tellQueue(ChatColor.YELLOW + player.getName() + " left the queue. (" + multiplayerQueue.size() + "/" + getMaxPlayers() + ")");
            return;
        }
        leaveQueues(uuid);
        boolean first = multiplayerQueue.isEmpty();
        multiplayerQueue.add(uuid);
        if (first) {
            startCountdown(getWaitSeconds());
            addedTime.add(uuid);
        } else if (addedTime.add(uuid)) {
            secondsLeft += getExtraSeconds();
        }
        giveVoteItem(player);
        String count = " (" + multiplayerQueue.size() + "/" + getMaxPlayers() + ")";
        for (UUID id : multiplayerQueue) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;
            p.sendMessage(ChatColor.GREEN + (id.equals(uuid) ? "You" : player.getName()) + " joined the Multiplayer queue!" + count);
            if (multiplayerQueue.size() < getMaxPlayers()) {
                p.sendMessage(ChatColor.GRAY + (first ? "Waiting " + secondsLeft + " seconds for more players."
                        : "Starting in " + secondsLeft + " seconds."));
            }
        }
        plugin.getLogger().info(player.getName() + " joined the Multiplayer queue." + count);
        checkQueues();
        tellIfWaiting(player);
    }

    private void tellQueue(String message) {
        for (UUID id : multiplayerQueue) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) p.sendMessage(message);
        }
    }

    /** Begins a new countdown for the players in the queue. */
    private void startCountdown(int seconds) {
        stopCountdown();
        secondsLeft = seconds;
        countdown = new BukkitRunnable() {
            @Override
            public void run() {
                if (secondsLeft > 0) secondsLeft--;
                checkQueues();
                if (countdown == this) showCountdown();
            }
        };
        countdown.runTaskTimer(plugin, 20L, 20L);
    }

    private void stopCountdown() {
        if (countdown != null) countdown.cancel();
        countdown = null;
        addedTime.clear();
    }

    /** Shows everyone in the queue, above their hotbar, what they are waiting for. */
    private void showCountdown() {
        String players = ChatColor.GRAY + " (" + multiplayerQueue.size() + "/" + getMaxPlayers() + " players)";
        String text = secondsLeft > 0 ? ChatColor.GREEN + "Match starts in " + secondsLeft + "s"
                : multiplayerQueue.size() < 2 ? ChatColor.YELLOW + "Waiting for another player"
                : ChatColor.YELLOW + "Waiting for the current match to end";
        for (UUID id : multiplayerQueue) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) p.sendActionBar(net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.legacySection().deserialize(text + players));
        }
    }

    private void tellIfWaiting(Player player) {
        if (activeVotes.containsKey(player.getUniqueId()) || canStart()) return;
        player.sendMessage(ChatColor.YELLOW + "Another match is being played. Yours starts when it's over.");
    }

    /** Display name + identity of the queued-player "Map Vote" paper item. */
    public static final String VOTE_ITEM_NAME = ChatColor.AQUA + "" + ChatColor.BOLD + "Map Vote";

    public boolean isVoteItem(ItemStack item) {
        return item != null && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(
                        com.pauljang.towerDefense.TDKeys.QUEUE_VOTE_ITEM,
                        org.bukkit.persistence.PersistentDataType.BYTE);
    }

    /** Gives the MP-queue player a non-droppable paper that opens the map-vote panel on right-click. */
    public void giveVoteItem(Player player) {
        removeVoteItem(player); // avoid duplicates
        ItemStack paper = new ItemStack(Material.PAPER);
        ItemMeta meta = paper.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(VOTE_ITEM_NAME);
            meta.setLore(Arrays.asList(
                    ChatColor.GRAY + "Right-click to open the map vote.",
                    ChatColor.DARK_GRAY + "Given while you're in the multiplayer queue."));
            meta.getPersistentDataContainer().set(
                    com.pauljang.towerDefense.TDKeys.QUEUE_VOTE_ITEM,
                    org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1);
            paper.setItemMeta(meta);
        }
        player.getInventory().setItem(0, paper);
    }

    /** Strips any Map Vote item from the player (on leaving the queue / entering a match). */
    public void removeVoteItem(Player player) {
        org.bukkit.inventory.PlayerInventory inv = player.getInventory();
        for (int i = 0; i < inv.getSize(); i++) {
            if (isVoteItem(inv.getItem(i))) inv.setItem(i, null);
        }
    }

    /**
     * Whether a new match can start. A server can only run one at a time, because the plots, paths and
     * castles are shared. With orchestration each match has a server of its own, so there is no limit.
     */
    public boolean canStart() {
        if (plugin.getGameManager().isOrchestrated()) return true;
        return activeVotes.isEmpty() && !plugin.getGameManager().isMatchRunning();
    }

    /** Starts the map vote for everyone whose wait is over, as far as the server has room. */
    public void checkQueues() {
        while (!singlePlayerQueue.isEmpty() && canStart()) {
            startVoting(new ArrayList<>(List.of(singlePlayerQueue.remove(0))), true);
        }
        while (canStart() && (multiplayerQueue.size() >= getMaxPlayers() || (multiplayerQueue.size() >= 2 && secondsLeft <= 0))) {
            startFromQueue();
        }
    }

    /** Starts a vote with the players at the front of the queue. Anyone left over gets a new countdown. */
    private void startFromQueue() {
        List<UUID> first = multiplayerQueue.subList(0, Math.min(multiplayerQueue.size(), getMaxPlayers()));
        List<UUID> ids = new ArrayList<>(first);
        first.clear();
        stopCountdown();
        if (!multiplayerQueue.isEmpty()) {
            startCountdown(getWaitSeconds());
            addedTime.addAll(multiplayerQueue);
        }
        cameFromQueue.addAll(ids);
        startVoting(ids, false);
    }

    /** A player left the server: takes them out of the queues and cancels the vote they were in. */
    public void playerLeft(Player player) {
        UUID uuid = player.getUniqueId();
        leaveQueues(uuid);
        pendingDifficulty.remove(uuid);
        cameFromQueue.remove(uuid);
        VotingSession session = activeVotes.get(uuid);
        if (session != null) session.playerLeft(player);
        else checkQueues();
    }

    /** Puts players whose match was cancelled before it began back at the front of the queue. */
    public void requeue(List<UUID> ids) {
        List<UUID> back = new ArrayList<>(ids);
        Collections.reverse(back);
        for (UUID id : back) {
            Player p = Bukkit.getPlayer(id);
            if (!cameFromQueue.remove(id) || p == null) continue; // a duel, or gone
            leaveQueues(id);
            // They already waited once, so a short countdown is enough.
            if (multiplayerQueue.isEmpty()) startCountdown(getExtraSeconds());
            multiplayerQueue.add(0, id);
            addedTime.add(id);
            giveVoteItem(p);
            p.sendMessage(ChatColor.YELLOW + "You're back at the front of the Multiplayer queue.");
        }
        checkQueues();
    }

    /**
     * Starts a 1v1 duel between two specific players (from {@code /td challenge} + {@code /td accept}),
     * reusing the normal multiplayer map-vote -> startMatch pipeline rather than a parallel state
     * machine. Pulls both players out of the regular queues first so they can't be double-booked.
     */
    public void startDuel(Player p1, Player p2) {
        for (Player p : List.of(p1, p2)) {
            UUID uuid = p.getUniqueId();
            leaveQueues(uuid);
            cameFromQueue.remove(uuid);
            removeVoteItem(p);
        }
        startVoting(new ArrayList<>(List.of(p1.getUniqueId(), p2.getUniqueId())), false);
    }

    private void startVoting(List<UUID> playerIds, boolean singlePlayer) {
        String mode = singlePlayer ? "Single Player" : "Multiplayer";
        plugin.getLogger().info("Starting voting for " + mode + " mode with " + playerIds.size() + " players");

        List<MapManager.MapData> allMaps = plugin.getMapManager().getAvailableMaps(singlePlayer);
        plugin.getLogger().info("Found " + allMaps.size() + " " + mode + " maps available");

        if (allMaps.isEmpty()) {
            plugin.getLogger().warning("No " + mode + " maps found! Check GAME_WORLD_TEMPLATES/" + (singlePlayer ? "SINGLE_PLAYER" : "MULTI_PLAYER") + "/");
            for (UUID id : playerIds) {
                Player p = Bukkit.getPlayer(id);
                if (p != null) p.sendMessage(ChatColor.RED + "No maps available for this mode!");
            }
            return;
        }

        // Show ALL maps for this mode in a consistent (already-sorted) order, capped to what the panel
        // can display, rather than 3 random picks.
        List<MapManager.MapData> options = new ArrayList<>(allMaps);
        if (options.size() > VotingSession.MAX_OPTIONS) {
            options = new ArrayList<>(options.subList(0, VotingSession.MAX_OPTIONS));
        }

        VotingSession session = new VotingSession(playerIds, options, singlePlayer);
        for (UUID id : playerIds) {
            activeVotes.put(id, session);
            Player p = Bukkit.getPlayer(id);
            if (p != null) session.openGUI(p);
        }
        
        session.startTimer();
    }

    public VotingSession getSession(UUID uuid) {
        return activeVotes.get(uuid);
    }

    /**
     * Opens the single-player difficulty picker for {@code player} after they've settled on a map.
     * The chosen map is held in {@link #pendingDifficulty} until they click a difficulty in
     * {@link #chooseDifficulty}, which actually starts the match.
     */
    public void openDifficultyGUI(Player player, MapManager.MapData map) {
        pendingDifficulty.put(player.getUniqueId(), map);

        com.pauljang.towerDefense.ui.TDMenuHolder holder =
                new com.pauljang.towerDefense.ui.TDMenuHolder(com.pauljang.towerDefense.ui.TDMenuHolder.MenuType.CHOOSE_DIFFICULTY);
        Inventory gui = Bukkit.createInventory(holder, 27, ChatColor.DARK_GREEN + "" + ChatColor.BOLD + "Choose Difficulty");
        holder.setInventory(gui);

        ItemStack border = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        ItemMeta borderMeta = border.getItemMeta();
        if (borderMeta != null) { borderMeta.setDisplayName(" "); border.setItemMeta(borderMeta); }
        for (int i = 0; i < 27; i++) gui.setItem(i, border);

        for (Difficulty d : Difficulty.values()) {
            ItemStack item = new ItemStack(d.getIcon());
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                meta.setDisplayName(d.getColor() + "" + ChatColor.BOLD + d.getDisplayName());
                meta.setLore(Arrays.asList(
                        ChatColor.GRAY + d.getLoreLine1(),
                        ChatColor.GRAY + d.getLoreLine2(),
                        "",
                        ChatColor.YELLOW + "Click to play on " + d.getColoredName() + ChatColor.YELLOW + "!"));
                item.setItemMeta(meta);
            }
            gui.setItem(d.getGuiSlot(), item);
        }

        player.openInventory(gui);
        // Don't let someone who never picks hold up the players waiting behind them.
        Bukkit.getScheduler().runTaskLater(plugin, this::checkQueues, 20L * 30L);
    }

    /** True while {@code player} is on the difficulty-picker screen with a pending map selection. */
    public boolean isPickingDifficulty(UUID uuid) {
        return pendingDifficulty.containsKey(uuid);
    }

    /** Drops a pending difficulty selection (player escaped the picker) and returns them to the lobby. */
    public void cancelDifficultySelection(Player player) {
        if (pendingDifficulty.remove(player.getUniqueId()) != null) {
            player.sendMessage(ChatColor.YELLOW + "Match cancelled. Click Single Player to queue again.");
            checkQueues();
        }
    }

    /** Locks in the chosen difficulty and starts the player's single-player match. */
    public void chooseDifficulty(Player player, Difficulty difficulty) {
        MapManager.MapData map = pendingDifficulty.remove(player.getUniqueId());
        if (map == null) return; // stale click (e.g. match already starting)

        player.closeInventory();
        if (!canStart()) { // someone else's match began while they were choosing
            singlePlayerQueue.add(player.getUniqueId());
            tellIfWaiting(player);
            return;
        }
        player.sendMessage(ChatColor.GREEN + "Difficulty: " + difficulty.getColoredName());
        plugin.getGameManager().startMatch(
                new ArrayList<>(Collections.singletonList(player.getUniqueId())), map, difficulty);
    }

    /**
     * Admin force-start: immediately begin the multiplayer map vote with whoever is currently queued,
     * without waiting for the countdown. Returns false if nobody is queued or another match is still
     * being played.
     */
    public boolean forceStartMultiplayer() {
        if (multiplayerQueue.isEmpty() || !canStart()) return false;
        startFromQueue();
        return true;
    }

    public class VotingSession {
        private final List<UUID> participants;
        private final List<MapManager.MapData> options;
        private final boolean singlePlayer;
        private final Map<UUID, Integer> votes = new HashMap<>();
        private int timeLeft = 15;
        private BukkitRunnable timerTask;
        private boolean finished = false;
        // Teams of two or more can be chosen during the vote: player -> "1" (Blue) or "2" (Red).
        private final Map<UUID, String> teamPicks = new HashMap<>();
        private static final int BLUE_SLOT = 48;
        private static final int RED_SLOT = 50;

        public VotingSession(List<UUID> participants, List<MapManager.MapData> options, boolean singlePlayer) {
            this.participants = participants;
            this.options = options;
            this.singlePlayer = singlePlayer;
        }

        public void castVote(UUID uuid, int mapIndex) {
            votes.put(uuid, mapIndex);
            // Single player: there's no one else to wait for, so skip the countdown and start the match
            // immediately once the lone player has voted.
            if (singlePlayer) {
                if (timerTask != null) timerTask.cancel();
                finishVoting();
                return;
            }
            for (UUID id : participants) {
                Player p = Bukkit.getPlayer(id);
                if (p != null) openGUI(p);
            }
        }

        private boolean hasTeams() {
            return participants.size() > 2;
        }

        /** Handles a click on one of the team buttons. Returns false if the slot isn't one. */
        public boolean pickTeam(Player player, int slot) {
            if (!hasTeams() || (slot != BLUE_SLOT && slot != RED_SLOT)) return false;
            String team = slot == BLUE_SLOT ? "1" : "2";
            UUID uuid = player.getUniqueId();
            if (team.equals(teamPicks.get(uuid))) {
                teamPicks.remove(uuid);
            } else if (membersOf(team).size() >= teamSize(team)) {
                player.sendMessage(ChatColor.RED + "That team is full.");
                return true;
            } else {
                teamPicks.put(uuid, team);
            }
            for (UUID id : participants) {
                Player p = Bukkit.getPlayer(id);
                if (p != null && p.getOpenInventory().getTitle().contains("Vote")) openGUI(p);
            }
            return true;
        }

        private int teamSize(String team) {
            return "1".equals(team) ? (participants.size() + 1) / 2 : participants.size() / 2;
        }

        private List<UUID> membersOf(String team) {
            List<UUID> members = new ArrayList<>();
            for (UUID id : participants) if (team.equals(teamPicks.get(id))) members.add(id);
            return members;
        }

        /**
         * The players in the order a match expects: Blue, Red, Blue, Red. Whoever didn't choose fills the
         * free places in queue order, so two players who queued one after the other tend to stay together.
         */
        private List<UUID> inTeamOrder() {
            if (!hasTeams()) return new ArrayList<>(participants);
            for (UUID id : participants) {
                if (!teamPicks.containsKey(id)) {
                    teamPicks.put(id, membersOf("1").size() < teamSize("1") ? "1" : "2");
                }
            }
            List<UUID> blue = membersOf("1");
            List<UUID> red = membersOf("2");
            List<UUID> order = new ArrayList<>();
            for (int i = 0; i < blue.size(); i++) {
                order.add(blue.get(i));
                if (i < red.size()) order.add(red.get(i));
            }
            return order;
        }

        private ItemStack teamButton(String team) {
            boolean blue = "1".equals(team);
            ItemStack item = new ItemStack(blue ? Material.BLUE_WOOL : Material.RED_WOOL);
            ItemMeta meta = item.getItemMeta();
            List<UUID> members = membersOf(team);
            meta.setDisplayName((blue ? ChatColor.BLUE + "" + ChatColor.BOLD + "Blue Team" : ChatColor.RED + "" + ChatColor.BOLD + "Red Team")
                    + ChatColor.GRAY + " (" + members.size() + "/" + teamSize(team) + ")");
            List<String> lore = new ArrayList<>();
            for (UUID id : members) {
                Player p = Bukkit.getPlayer(id);
                if (p != null) lore.add(ChatColor.WHITE + p.getName());
            }
            lore.add("");
            lore.add(ChatColor.YELLOW + "Click to join or leave this team.");
            lore.add(ChatColor.GRAY + "Anyone who doesn't choose gets a free place.");
            meta.setLore(lore);
            item.setItemMeta(meta);
            return item;
        }

        /** Someone left the server during the vote. The rest play on, unless only one player remains. */
        private void playerLeft(Player leaver) {
            if (finished) return;
            UUID gone = leaver.getUniqueId();
            if (participants.size() > 2) {
                participants.remove(gone);
                activeVotes.remove(gone);
                votes.remove(gone);
                teamPicks.remove(gone);
                // The teams may have shrunk: whoever joined an overfull one last has to choose again.
                for (String team : List.of("1", "2")) {
                    List<UUID> members = membersOf(team);
                    while (members.size() > teamSize(team)) teamPicks.remove(members.remove(members.size() - 1));
                }
                for (UUID id : participants) {
                    Player p = Bukkit.getPlayer(id);
                    if (p == null) continue;
                    p.sendMessage(ChatColor.YELLOW + leaver.getName() + " left during the vote. The match goes on without them.");
                    if (p.getOpenInventory().getTitle().contains("Vote")) openGUI(p);
                }
                return;
            }
            finished = true;
            if (timerTask != null) timerTask.cancel();
            List<UUID> rest = new ArrayList<>(participants);
            rest.remove(leaver.getUniqueId());
            for (UUID id : participants) activeVotes.remove(id);
            for (UUID id : rest) {
                Player p = Bukkit.getPlayer(id);
                if (p == null) continue;
                p.closeInventory();
                p.sendMessage(ChatColor.RED + leaver.getName() + " left during the vote. Match cancelled.");
            }
            requeue(rest);
        }

        // The vote panel lays maps into the inner area of a 54-slot inventory (4 rows x 7 columns).
        static final int MAX_OPTIONS = 28;

        /** Inner content slot (skipping the border) for the i-th map option. */
        static int innerSlot(int i) {
            int row = 1 + i / 7;
            int col = 1 + i % 7;
            return row * 9 + col;
        }

        /** Maps a clicked raw slot back to a map option index, or -1 if it isn't a map button. */
        public int slotToOption(int rawSlot) {
            for (int i = 0; i < options.size(); i++) {
                if (innerSlot(i) == rawSlot) return i;
            }
            return -1;
        }

        public void openGUI(Player player) {
            com.pauljang.towerDefense.ui.TDMenuHolder holder =
                    new com.pauljang.towerDefense.ui.TDMenuHolder(com.pauljang.towerDefense.ui.TDMenuHolder.MenuType.VOTE_MAP);
            Inventory gui = Bukkit.createInventory(holder, 54, ChatColor.BLUE + "Vote for a Map! (" + timeLeft + "s)");
            holder.setInventory(gui);

            ItemStack border = new ItemStack(Material.BLUE_STAINED_GLASS_PANE);
            ItemMeta borderMeta = border.getItemMeta();
            if (borderMeta != null) { borderMeta.setDisplayName(" "); border.setItemMeta(borderMeta); }
            for (int i = 0; i < 54; i++) {
                if (i < 9 || i >= 45 || i % 9 == 0 || i % 9 == 8) gui.setItem(i, border);
            }

            for (int i = 0; i < options.size(); i++) {
                MapManager.MapData map = options.get(i);
                int mapVotes = 0;
                for (Integer v : votes.values()) if (v == i) mapVotes++;

                ItemStack item = new ItemStack(Material.PAPER);
                ItemMeta meta = item.getItemMeta();
                meta.setDisplayName(ChatColor.YELLOW + "" + ChatColor.BOLD + map.getDisplayName());
                meta.setLore(Arrays.asList(
                    ChatColor.GRAY + "Author: " + ChatColor.WHITE + map.getAuthor(),
                    ChatColor.GREEN + "Votes: " + ChatColor.WHITE + mapVotes,
                    "",
                    ChatColor.YELLOW + "Click to vote for this map!"
                ));
                item.setItemMeta(meta);
                gui.setItem(innerSlot(i), item);
            }
            if (hasTeams()) {
                gui.setItem(BLUE_SLOT, teamButton("1"));
                gui.setItem(RED_SLOT, teamButton("2"));
            }

            player.openInventory(gui);
        }

        public void startTimer() {
            timerTask = new BukkitRunnable() {
                @Override
                public void run() {
                    timeLeft--;
                    if (timeLeft <= 0) {
                        cancel();
                        finishVoting();
                        return;
                    }
                    for (UUID id : participants) {
                        Player p = Bukkit.getPlayer(id);
                        if (p != null && p.getOpenInventory().getTitle().contains("Vote")) {
                            openGUI(p);
                        }
                    }
                }
            };
            timerTask.runTaskTimer(plugin, 20L, 20L);
        }

        private void finishVoting() {
            // Guard against running twice (e.g. a single-player vote firing right as the timer expires).
            if (finished) return;
            finished = true;
            int[] voteCounts = new int[options.size()];
            for (Integer v : votes.values()) voteCounts[v]++;

            int winnerIdx = 0;
            for (int i = 1; i < voteCounts.length; i++) {
                if (voteCounts[i] > voteCounts[winnerIdx]) winnerIdx = i;
            }

            MapManager.MapData winner = options.get(winnerIdx);
            for (UUID id : participants) {
                activeVotes.remove(id);
                Player p = Bukkit.getPlayer(id);
                if (p != null) {
                    p.closeInventory();
                    removeVoteItem(p); // entering a match — the queue vote item is no longer needed
                    p.sendMessage(ChatColor.GREEN + "Map selected: " + winner.getDisplayName());
                }
            }

            // Single player: let the lone player pick a difficulty before the match starts. The match
            // is launched from chooseDifficulty once they click. Multiplayer always runs on NORMAL.
            if (singlePlayer) {
                Player p = Bukkit.getPlayer(participants.get(0));
                if (p != null) {
                    openDifficultyGUI(p, winner);
                    return;
                }
            }

            plugin.getGameManager().startMatch(inTeamOrder(), winner);
        }
    }
}
