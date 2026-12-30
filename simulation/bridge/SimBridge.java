import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.core.GameManager;
import com.pauljang.towerDefense.core.GameState;
import com.pauljang.towerDefense.core.Match;
import com.pauljang.towerDefense.data.TDWaypoint;
import com.pauljang.towerDefense.entities.MobStateProfile;
import com.pauljang.towerDefense.entities.TDMob;
import com.pauljang.towerDefense.towers.Tower;
import com.pauljang.towerDefense.towers.TowerManager;
import com.pauljang.towerDefense.towers.TowerType;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Plays bot-versus-bot matches for the Python runner, over a loopback socket. Every {@code sim.interval}
 * ticks the game stops while both players choose their moves, so thinking time never affects a match.
 *
 * <p>Everything the players learn about the game's numbers is the text on the real menus.
 */
public final class SimBridge extends JavaPlugin implements Listener {

    private static final Map<String, Integer> UPGRADE_SLOTS = Map.of("gold_gen", 4, "sword", 10, "bow", 11,
            "overcharge", 12, "freeze", 13, "damage_storm", 14, "haste_rush", 21, "tower_emp", 22, "slow_shield", 23);
    private static final Gson GSON = new Gson();

    private record PathPoint(Location at, double fromStart) {}

    private TowerDefense td;
    private GameManager gm;
    private BufferedReader in;
    private PrintWriter out;
    private int interval;
    private int maxTicks;
    private final Map<String, Bot> bots = new HashMap<>();
    private List<Bot> playing = List.of();
    private Match match;
    private int liveTick;
    private long startedNanos;
    private final Map<String, List<PathPoint>> paths = new HashMap<>();
    private final List<Set<String>> knownTowers = List.of(new HashSet<>(), new HashSet<>());
    private JsonArray results = new JsonArray();
    private final boolean watch = Boolean.getBoolean("sim.watch");
    private JsonObject waitingOrder; // a match held back until someone joins to watch

    @Override
    public void onEnable() {
        td = (TowerDefense) Bukkit.getPluginManager().getPlugin("Tower_Defense");
        gm = td.getGameManager();
        interval = Integer.getInteger("sim.interval", 100);
        Bukkit.getPluginManager().registerEvents(this, this);
        maxTicks = Integer.getInteger("sim.maxticks", 45 * 60 * 20);
        Bukkit.getScheduler().runTaskLater(this, () -> guarded(() -> {
            Socket socket = new Socket(InetAddress.getLoopbackAddress(), Integer.getInteger("sim.port"));
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new PrintWriter(new java.io.OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), false);
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "tick rate " + Integer.getInteger("sim.rate", 10000)); // default: as fast as the CPU allows
            nextMatch();
            Bukkit.getScheduler().runTaskTimer(this, () -> guarded(this::tick), 1L, 1L);
        }), 40L);
    }

    private interface Step { void run() throws Exception; }

    /** Any failure ends this server, so a broken run can't produce bad statistics. */
    private void guarded(Step step) {
        try {
            step.run();
        } catch (Throwable e) {
            e.printStackTrace();
            if (out != null) {
                JsonObject o = message("error");
                o.addProperty("error", e.toString());
                out.println(GSON.toJson(o));
                out.flush();
            }
            Bukkit.getScheduler().cancelTasks(this);
            Bukkit.shutdown();
        }
    }

    private static JsonObject message(String type) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        return o;
    }

    private JsonObject ask(JsonObject message) throws Exception {
        out.println(GSON.toJson(message));
        out.flush();
        String line = in.readLine();
        if (line == null) throw new IllegalStateException("The runner closed the connection");
        return GSON.fromJson(line, JsonObject.class);
    }

    private void nextMatch() throws Exception {
        JsonObject order = ask(message("ready"));
        if (order.has("quit")) {
            Bukkit.getScheduler().cancelTasks(this);
            Bukkit.shutdown();
            return;
        }
        match = null;
        if (watch && viewers().isEmpty()) waitingOrder = order;
        else startMatch(order);
    }

    /** People who joined to spectate. */
    private List<Player> viewers() {
        return Bukkit.getOnlinePlayers().stream().filter(p -> bots.values().stream().noneMatch(b -> b.id.equals(p.getUniqueId())))
                .map(p -> (Player) p).toList();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        // After the plugin has finished sending the newcomer to the lobby.
        if (watch) Bukkit.getScheduler().runTaskLater(this, () -> {
            if (match != null) spectate(event.getPlayer());
        }, 20L);
    }

    private void spectate(Player p) {
        if (!p.isOnline() || playing.stream().anyMatch(b -> b.id.equals(p.getUniqueId()))) return;
        p.getInventory().clear();
        p.setGameMode(GameMode.SPECTATOR);
        p.teleport(paths.get("1").get(0).at.clone().add(0, 12, 0));
        p.sendMessage(ChatColor.YELLOW + "You are watching " + playing.get(0).name + " (blue) against "
                + playing.get(1).name + " (red). Their moves appear in chat.");
    }

    private void startMatch(JsonObject order) {
        playing = new ArrayList<>();
        for (JsonElement n : order.getAsJsonArray("players")) {
            playing.add(bots.computeIfAbsent(n.getAsString(), name -> new Bot(td, name)));
        }
        String map = order.get("map").getAsString();
        gm.startMatch(playing.stream().map(b -> b.id).toList(), td.getMapManager().getAvailableMaps(false).stream()
                .filter(m -> m.getId().equals(map)).findFirst().orElseThrow());
        startedNanos = System.nanoTime();
    }

    private String arena(int player) {
        return player == 0 ? "1" : "2";
    }

    private void tick() throws Exception {
        if (waitingOrder != null) {
            if (viewers().isEmpty()) return;
            JsonObject order = waitingOrder;
            waitingOrder = null;
            startMatch(order);
            return;
        }
        if (match == null) {
            for (Match m : gm.getActiveMatches()) {
                if (m.getCurrentState() == GameState.ACTIVE) begin(m);
            }
            for (Bot b : playing) b.readChat();
            return;
        }
        if (match.getCurrentState() == GameState.ENDED || liveTick >= maxTicks) {
            finish();
            return;
        }
        if (liveTick % interval == 0) takeTurns();
        for (int i = 0; i < playing.size(); i++) playing.get(i).tick(match, arena(i), liveTick);
        liveTick++;
    }

    private void begin(Match m) throws Exception {
        match = m;
        liveTick = 0;
        knownTowers.forEach(Set::clear);
        results = new JsonArray();
        World world = m.getWorld();
        // Grass spreading, crops and so on: half the server's work, and nothing in a match depends on it.
        world.setGameRule(org.bukkit.GameRule.RANDOM_TICK_SPEED, Integer.getInteger("sim.randomTicks", 0));
        JsonObject start = message("match_start");
        start.addProperty("match_id", m.getMatchId().toString());
        start.addProperty("castle_health", m.getArenaHealth().get("1"));
        JsonArray plots = new JsonArray();
        for (int i = 0; i < 2; i++) {
            String arena = arena(i);
            paths.put(arena, tracePath(arena));
            // Both lanes stay loaded wherever the players are, as they do when people play side by side.
            for (PathPoint p : paths.get(arena)) {
                for (int dx = -2; dx <= 2; dx++) {
                    for (int dz = -2; dz <= 2; dz++) {
                        world.addPluginChunkTicket((p.at.getBlockX() >> 4) + dx, (p.at.getBlockZ() >> 4) + dz, this);
                    }
                }
            }
            plots.add(describePlots(world, arena));
        }
        start.add("plots", plots);
        // Only for the live page; the players are never given this.
        JsonObject drawing = new JsonObject();
        for (int i = 0; i < 2; i++) {
            JsonObject lane = new JsonObject();
            JsonArray road = new JsonArray();
            for (PathPoint p : paths.get(arena(i))) road.add(spot(p.at));
            lane.add("road", road);
            JsonObject spots = new JsonObject();
            for (String id : plots.get(i).getAsJsonObject().keySet()) spots.add(id, spot(td.getPlotConfigManager().getPlotCenter(id)));
            lane.add("plots", spots);
            drawing.add(arena(i), lane);
        }
        start.add("drawing", drawing);
        Player viewer = playing.get(0).player();
        td.getTowerManager().openBuyTowerGUI(viewer, plots.get(0).getAsJsonObject().keySet().iterator().next());
        JsonObject towers = new JsonObject();
        for (int slot = 0; slot < 54; slot++) {
            int index = td.getTowerManager().buyTowerSlotIndex(slot);
            if (index >= 0 && index < td.getTowerManager().getBuyTowerOrder().size()) {
                towers.addProperty(td.getTowerManager().getBuyTowerOrder().get(index).name().toLowerCase(), text(top(viewer), slot));
            }
        }
        // The tower's upgrade menu shows this, which any player opens sooner or later.
        int spikes = 1 + td.getTowerConfigManager().getStat(TowerType.DRIPSTONE, 2, "spike_rows", 0)
                * td.getTowerConfigManager().getStat(TowerType.DRIPSTONE, 2, "spike_columns", 1);
        towers.addProperty("dripstone", towers.get("dripstone").getAsString() + "\nSpikes at level 2: " + spikes);
        start.add("tower_menu", towers);
        JsonObject mobs = new JsonObject();
        for (String chain : chains()) {
            td.getMobManager().openMobTierGUI(viewer, chain);
            JsonObject tiers = new JsonObject();
            for (int tier = 1; tier <= 5; tier++) {
                String text = text(top(viewer), 9 + tier);
                if (!text.isBlank()) tiers.addProperty(String.valueOf(tier), text);
            }
            mobs.add(chain, tiers);
        }
        start.add("mob_menu", mobs);
        // What the upgrades menu asks for each next level.
        JsonObject costs = new JsonObject();
        for (String[] item : new String[][]{{"gold_gen", "gold-gen", "4"}, {"sword", "sword", "5"}, {"bow", "bow", "3"}}) {
            JsonArray levels = new JsonArray();
            for (int level = 2; level <= Integer.parseInt(item[2]); level++) {
                levels.add(td.getConfig().getInt("upgrades." + item[1] + ".upgrade-costs.level" + level));
            }
            costs.add(item[0], levels);
        }
        start.add("xp_costs", costs);
        viewer.closeInventory();
        viewers().forEach(this::spectate);
        ask(start);
    }

    /** The mob chains the real spawner menu offers. */
    private List<String> chains() {
        return td.getMobManager().getUpgradeRegistry().getAvailableChains().stream()
                .filter(c -> !c.equals("endermite")).sorted().toList();
    }

    private static Inventory top(Player p) {
        return p.getOpenInventory().getTopInventory();
    }

    /** A menu item as the player reads it: its name, then its description. */
    private static String text(Inventory menu, int slot) {
        ItemStack item = menu.getItem(slot);
        ItemMeta meta = item == null ? null : item.getItemMeta();
        if (meta == null || !meta.hasDisplayName()) return "";
        List<String> lines = new ArrayList<>(List.of(meta.getDisplayName()));
        if (meta.hasLore()) lines.addAll(meta.getLore());
        return String.join("\n", lines).replaceAll("§.", "").strip();
    }

    /** Points one block apart along every branch of a lane, with their distance from its start. */
    private List<PathPoint> tracePath(String arena) {
        Map<String, TDWaypoint> graph = td.getWaypointConfigManager().getWaypointGraph(match, arena);
        List<PathPoint> points = new ArrayList<>();
        Map<String, Double> reached = new HashMap<>(Map.of("0", 0.0)); // also stops at loops in the map
        Deque<String> open = new ArrayDeque<>(List.of("0"));
        while (!open.isEmpty()) {
            TDWaypoint from = graph.get(open.poll());
            for (String nextId : from.getNextIds()) {
                TDWaypoint to = graph.get(nextId);
                if (to == null) continue;
                double start = reached.get(from.getId());
                double length = from.getLocation().distance(to.getLocation());
                for (double d = 0; d < length; d++) {
                    points.add(new PathPoint(from.getLocation().clone().add(to.getLocation().toVector()
                            .subtract(from.getLocation().toVector()).multiply(d / length)), start + d));
                }
                if (reached.putIfAbsent(nextId, start + length) == null) open.add(nextId);
            }
        }
        return points;
    }

    /** What a player can see about each plot: its size, and how much of the lane is close to it. */
    private JsonObject describePlots(World world, String arena) {
        JsonObject all = new JsonObject();
        for (String id : td.getPlotConfigManager().getPlotIdsInWorld(world)) {
            if (!arena.equals(td.getPlotConfigManager().getPlotArena(id))) continue;
            Location center = td.getPlotConfigManager().getPlotCenter(id);
            Location[] bounds = td.getPlotConfigManager().getPlotBounds(id);
            if (center == null || bounds == null) continue;
            JsonObject plot = new JsonObject();
            plot.addProperty("size", Math.abs(bounds[1].getBlockX() - bounds[0].getBlockX()) + 1);
            plot.addProperty("x", center.getX());
            plot.addProperty("z", center.getZ());
            JsonObject near = new JsonObject();
            for (int radius : new int[]{8, 12, 16}) {
                int count = 0;
                for (PathPoint p : paths.get(arena)) if (flatDistance(p.at, center) <= radius) count++;
                near.addProperty(String.valueOf(radius), count);
            }
            plot.add("path_blocks_within", near);
            PathPoint closest = closest(arena, center);
            plot.addProperty("path_distance", round(flatDistance(closest.at, center)));
            plot.addProperty("lane_position", round(closest.fromStart / laneLength(arena)));
            all.add(id, plot);
        }
        return all;
    }

    private static JsonArray spot(Location at) {
        JsonArray xz = new JsonArray();
        xz.add(Math.round(at.getX() * 10) / 10.0);
        xz.add(Math.round(at.getZ() * 10) / 10.0);
        return xz;
    }

    private static double flatDistance(Location a, Location b) {
        return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
    }

    private PathPoint closest(String arena, Location at) {
        return Collections.min(paths.get(arena), Comparator.comparingDouble(p -> flatDistance(p.at, at)));
    }

    private double laneLength(String arena) {
        return paths.get(arena).stream().mapToDouble(PathPoint::fromStart).max().orElse(1);
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    private void takeTurns() throws Exception {
        JsonObject turn = message("turn");
        turn.addProperty("seconds", liveTick / 20);
        turn.addProperty("build_phase", match.isInGracePeriod());
        JsonArray views = new JsonArray();
        for (int i = 0; i < 2; i++) views.add(view(i));
        turn.add("players", views);
        turn.add("results", results);
        JsonArray mobSpots = new JsonArray(); // for the live page
        for (TDMob mob : match.getActiveMobs()) if (mob.getEntity().isValid()) mobSpots.add(spot(mob.getEntity().getLocation()));
        turn.add("mob_spots", mobSpots);
        JsonArray moves = ask(turn).getAsJsonArray("actions");
        results = new JsonArray();
        for (int i = 0; i < 2; i++) {
            JsonArray mine = new JsonArray();
            for (JsonElement action : moves.get(i).getAsJsonArray()) mine.add(act(i, action.getAsJsonObject()));
            results.add(mine);
        }
    }

    private JsonObject view(int i) {
        Bot bot = playing.get(i);
        String mine = arena(i);
        String theirs = arena(1 - i);
        JsonObject v = new JsonObject();
        v.addProperty("gold", gm.getGold(bot.id));
        v.addProperty("xp", gm.getExp(bot.id));
        v.addProperty("income_per_second", gm.getPlayerIncomeRate(bot.id));
        v.addProperty("my_castle", match.getArenaHealth().get(mine));
        v.addProperty("enemy_castle", match.getArenaHealth().get(theirs));
        v.addProperty("gold_gen_level", gm.getGoldGenLevel(bot.id));
        v.addProperty("sword_level", gm.getSwordLevel(bot.id));
        v.addProperty("bow_level", gm.getBowLevel(bot.id));
        v.addProperty("weapon", bot.weapon);
        JsonObject unlocked = new JsonObject();
        for (String chain : chains()) {
            int best = 1;
            for (int t = 2; t <= 5; t++) if (gm.isTierUnlocked(bot.id, chain, t)) best = t;
            unlocked.addProperty(chain, best);
        }
        v.add("mob_tiers_unlocked", unlocked);
        v.add("my_towers", towers(mine, playing.get(i).player()));
        v.add("enemy_towers", towers(theirs, null));
        v.add("mobs_attacking_me", mobs(mine));
        v.add("mobs_attacking_enemy", mobs(theirs));
        v.add("new_tower_menus", newTowerMenus(i, mine));
        return v;
    }

    /** `owner` also gets what repairing a withered tower costs, from its menu. */
    private JsonObject towers(String arena, Player owner) {
        JsonObject all = new JsonObject();
        for (Tower t : td.getTowerManager().getPlacedTowers().values()) {
            if (!arena.equals(td.getPlotConfigManager().getPlotArena(t.getPlotId()))) continue;
            JsonObject o = new JsonObject();
            o.addProperty("tower", t.getType().name().toLowerCase());
            o.addProperty("path", t.getPathId());
            o.addProperty("level", t.getLevel());
            if (owner != null && TowerManager.usesTargeting(t)) o.addProperty("mode", t.getTargetingMode().name().toLowerCase());
            if (t.isArmageddonDisabled()) {
                o.addProperty("withered", true);
                if (owner != null) {
                    td.getTowerManager().openManageTowerGUI(owner, t.getPlotId());
                    o.addProperty("repair", text(top(owner), 11));
                    owner.closeInventory();
                }
            } else if (t.isDisabled()) o.addProperty("disabled", true);
            all.add(t.getPlotId(), o);
        }
        return all;
    }

    /** Living mobs in a lane, grouped the way a player sees them: what they are and how far they have got. */
    private JsonArray mobs(String arena) {
        Map<String, double[]> groups = new TreeMap<>(); // count, furthest position, total health, sum of positions
        for (TDMob mob : match.getActiveMobs()) {
            if (!arena.equals(mob.getArena()) || !mob.getEntity().isValid()) continue;
            boolean unseen = mob.getEntity().hasPotionEffect(org.bukkit.potion.PotionEffectType.INVISIBILITY);
            double[] g = groups.computeIfAbsent((unseen ? "invisible " : "") + mob.getEntity().getType().name().toLowerCase(), k -> new double[4]);
            g[0]++;
            double position = closest(arena, mob.getEntity().getLocation()).fromStart / laneLength(arena);
            g[1] = Math.max(g[1], position);
            g[3] += position;
            g[2] += mob.getEntity().getHealth();
        }
        JsonArray list = new JsonArray();
        groups.forEach((type, g) -> {
            JsonObject o = new JsonObject();
            o.addProperty("mob", type);
            o.addProperty("count", (int) g[0]);
            o.addProperty("furthest", round(g[1]));
            o.addProperty("average", g[3] / g[0]);
            o.addProperty("total_health", (int) g[2]);
            list.add(o);
        });
        return list;
    }

    /** Upgrade menu text for each kind and level of tower, the first time this player owns one. */
    private JsonObject newTowerMenus(int i, String arena) {
        JsonObject menus = new JsonObject();
        Player p = playing.get(i).player();
        TowerManager tm = td.getTowerManager();
        for (Tower t : new ArrayList<>(tm.getPlacedTowers().values())) {
            if (!arena.equals(td.getPlotConfigManager().getPlotArena(t.getPlotId())) || t.isArmageddonDisabled()) continue;
            String kind = t.getType().name().toLowerCase() + "/" + (t.getPathId() == null ? "" : t.getPathId()) + "/" + t.getLevel();
            if (!knownTowers.get(i).add(kind)) continue;
            JsonObject menu = new JsonObject();
            if (TowerManager.isBranchingType(t.getType()) && t.getLevel() == 1) {
                tm.openPathPickerGUI(p, t.getPlotId(), t.getType());
                List<String> names = tm.getPathNamesInOrder(t.getType());
                int[] slots = TowerManager.pathPickerSlots(names.size());
                JsonObject choices = new JsonObject();
                for (int n = 0; n < names.size(); n++) choices.addProperty(names.get(n), text(top(p), slots[n]));
                menu.add("paths", choices);
                tm.clearPendingPathChoice(p.getUniqueId());
            } else {
                tm.openManageTowerGUI(p, t.getPlotId());
                menu.addProperty("stats", text(top(p), 13));
                menu.addProperty("upgrade", text(top(p), 22));
                menu.addProperty("sell", text(top(p), 40));
            }
            p.closeInventory();
            menus.add(kind, menu);
        }
        return menus;
    }

    /** Carries out one action by clicking the real menu, and reports what the game said. */
    private JsonObject act(int i, JsonObject a) {
        String reply;
        try {
            reply = perform(i, a);
        } catch (IllegalArgumentException e) {
            reply = "Invalid action: " + e.getMessage();
        }
        JsonObject o = new JsonObject();
        if (watch && !reply.isBlank()) {
            String line = (i == 0 ? ChatColor.BLUE : ChatColor.RED) + playing.get(i).name + ": " + ChatColor.GRAY + reply;
            viewers().forEach(p -> p.sendMessage(line));
        }
        o.add("action", a);
        o.addProperty("result", reply);
        return o;
    }

    private static String str(JsonObject a, String key) {
        if (!a.has(key) || a.get(key).isJsonNull()) throw new IllegalArgumentException("missing \"" + key + "\"");
        return a.get(key).getAsString();
    }

    private String perform(int i, JsonObject a) {
        Bot bot = playing.get(i);
        Player p = bot.player();
        TowerManager tm = td.getTowerManager();
        String kind = str(a, "do");
        try {
            switch (kind) {
                case "place" -> {
                    String plot = str(a, "plot");
                    if (!arena(i).equals(td.getPlotConfigManager().getPlotArena(plot))
                            || td.getPlotConfigManager().getPlotCenter(plot) == null) throw new IllegalArgumentException("not your plot");
                    if (tm.hasTower(plot)) throw new IllegalArgumentException("plot already has a tower");
                    int index = tm.getBuyTowerOrder().indexOf(TowerType.valueOf(str(a, "tower").toUpperCase()));
                    tm.openBuyTowerGUI(p, plot);
                    for (int slot = 0; slot < 54; slot++) {
                        if (tm.buyTowerSlotIndex(slot) == index) return bot.click(slot, ClickType.LEFT);
                    }
                    throw new IllegalArgumentException("tower is not for sale");
                }
                case "upgrade", "sell", "target" -> {
                    String plot = str(a, "plot");
                    Tower t = tm.getTower(plot);
                    if (t == null || !arena(i).equals(td.getPlotConfigManager().getPlotArena(plot))) {
                        throw new IllegalArgumentException("you have no tower there");
                    }
                    tm.openManageTowerGUI(p, plot);
                    if (t.isArmageddonDisabled()) {
                        if (!kind.equals("upgrade")) throw new IllegalArgumentException("tower is withered; upgrade repairs it");
                        return bot.click(11, ClickType.LEFT);
                    }
                    if (kind.equals("sell")) return bot.click(40, ClickType.LEFT);
                    if (kind.equals("target")) {
                        String mode = str(a, "mode");
                        for (int n = 0; n < 5 && !t.getTargetingMode().name().equalsIgnoreCase(mode); n++) {
                            tm.openManageTowerGUI(p, plot);
                            bot.click(31, ClickType.LEFT);
                        }
                        return "Targeting " + t.getTargetingMode().name().toLowerCase();
                    }
                    if (TowerManager.isBranchingType(t.getType()) && t.getLevel() == 1 && !t.hasPath()) {
                        List<String> names = tm.getPathNamesInOrder(t.getType());
                        int choice = names.indexOf(str(a, "path"));
                        if (choice < 0) throw new IllegalArgumentException("path must be one of " + names);
                        bot.click(22, ClickType.LEFT);
                        return bot.click(TowerManager.pathPickerSlots(names.size())[choice], ClickType.LEFT);
                    }
                    return bot.click(22, ClickType.LEFT);
                }
                case "queue", "unlock" -> {
                    String chain = str(a, "mob");
                    int tier = a.has("tier") ? a.get("tier").getAsInt() : 1;
                    if (!chains().contains(chain) || tier < 1 || tier > 5) throw new IllegalArgumentException("unknown mob or tier");
                    boolean owned = gm.isTierUnlocked(bot.id, chain, tier) || tier == 1;
                    if (kind.equals("unlock") == owned) {
                        throw new IllegalArgumentException(owned ? "already unlocked" : "unlock this tier first");
                    }
                    td.getMobManager().openMobTierGUI(p, chain);
                    if (kind.equals("unlock")) return bot.click(9 + tier, ClickType.LEFT);
                    int count = a.has("count") ? Math.max(1, Math.min(100, a.get("count").getAsInt())) : 1;
                    String reply = "";
                    while (count > 0) {
                        boolean five = count >= 5;
                        reply = bot.click(9 + tier, five ? ClickType.SHIFT_LEFT : ClickType.LEFT);
                        if (!reply.startsWith("Queued")) break;
                        count -= five ? 5 : 1;
                    }
                    return reply;
                }
                case "send" -> {
                    int before = match.getMobsSpawned().getOrDefault(bot.id, 0);
                    td.getMobManager().openMobSpawnerGUI(p);
                    String reply = bot.click(49, ClickType.LEFT);
                    int sent = match.getMobsSpawned().getOrDefault(bot.id, 0) - before;
                    return sent > 0 ? "Sent " + sent + " mobs" : reply.isBlank() ? "Nothing queued" : reply;
                }
                case "spell", "buy" -> {
                    Integer slot = UPGRADE_SLOTS.get(str(a, "name"));
                    if (slot == null || kind.equals("buy") != (slot <= 11)) throw new IllegalArgumentException("unknown name");
                    gm.openUpgradesGUI(p);
                    String reply = bot.click(slot, ClickType.LEFT);
                    return reply.isBlank() ? "Done" : reply;
                }
                case "weapon" -> {
                    String weapon = str(a, "name");
                    if (!List.of("sword", "bow", "none").contains(weapon)) throw new IllegalArgumentException("unknown weapon");
                    bot.weapon = weapon;
                    return "Using " + weapon;
                }
                default -> throw new IllegalArgumentException("unknown action \"" + kind + "\"");
            }
        } finally {
            p.closeInventory();
        }
    }

    private void finish() throws Exception {
        JsonObject end = message("match_end");
        boolean timeout = match.getCurrentState() != GameState.ENDED;
        end.addProperty("match_id", match.getMatchId().toString());
        end.addProperty("ticks", liveTick);
        end.addProperty("armageddon", match.isArmageddonActive());
        end.addProperty("wall_seconds", (System.nanoTime() - startedNanos) / 1e9);
        end.addProperty("castle_1", match.getArenaHealth().get("1"));
        end.addProperty("castle_2", match.getArenaHealth().get("2"));
        end.addProperty("timeout", timeout);
        match.getWorld().removePluginChunkTickets(this);
        gm.endMatch(match);
        ask(end);
        nextMatch();
    }
}
