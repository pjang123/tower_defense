package com.pauljang.towerDefense.bots;

import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.core.Match;
import com.pauljang.towerDefense.entities.TDMob;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Vector;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Queue;
import java.util.UUID;

/**
 * A player on the server with nobody behind it. It acts only in ways a person can: clicking menu items, flying,
 * swinging a sword and right-clicking gold barrels. Paper has no way to add one, so this uses the server's own
 * classes through reflection; if an update changes those, only the constructor, tick() and remove() need work.
 */
final class FakePlayer {

    private static final double FLY_SPEED = 0.4;   // blocks per tick, a bit slower than a sprinting person
    private static final double SWORD_REACH = 2.8; // a person's reach is 3
    private static final int PAUSE_BETWEEN_HITS = 8; // ticks on top of the sword's own cooldown

    final UUID id;
    final String name;
    private final Object server;
    private final Object handle;
    private final Object channel;
    private final Method doTick;
    private final Method flush;
    private final Method outbound;
    private int nextHit;

    FakePlayer(String name) throws ReflectiveOperationException {
        this.name = name;
        this.id = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
        Class<?> serverClass = Class.forName("net.minecraft.server.MinecraftServer");
        Class<?> profileClass = Class.forName("com.mojang.authlib.GameProfile");
        Class<?> connectionClass = Class.forName("net.minecraft.network.Connection");
        Class<?> directionClass = Class.forName("net.minecraft.network.protocol.PacketFlow");
        Class<?> cookieClass = Class.forName("net.minecraft.server.network.CommonListenerCookie");
        Class<?> playerClass = Class.forName("net.minecraft.server.level.ServerPlayer");
        Class<?> handlerClass = Class.forName("io.netty.channel.ChannelHandler");
        Class<?> channelClass = Class.forName("io.netty.channel.embedded.EmbeddedChannel");

        server = serverClass.getMethod("getServer").invoke(null);
        Object profile = profileClass.getConstructor(UUID.class, String.class).newInstance(id, name);
        Object connection = connectionClass.getConstructor(directionClass)
                .newInstance(directionClass.getField("SERVERBOUND").get(null));
        // A connection that leads nowhere: what the server sends piles up in a queue that tick() empties.
        Object handlers = Array.newInstance(handlerClass, 1);
        Array.set(handlers, 0, connection);
        channel = channelClass.getConstructor(handlers.getClass()).newInstance(handlers);
        connectionClass.getField("channel").set(connection, channel);
        Object cookie = cookieClass.getMethod("createInitial", profileClass, boolean.class).invoke(null, profile, false);
        Object world = serverClass.getMethod("overworld").invoke(server);
        Object settings = cookieClass.getMethod("clientInformation").invoke(cookie);
        handle = playerClass.getConstructor(serverClass, Class.forName("net.minecraft.server.level.ServerLevel"), profileClass,
                Class.forName("net.minecraft.server.level.ClientInformation")).newInstance(server, world, profile, settings);
        doTick = playerClass.getMethod("doTick");
        flush = channelClass.getMethod("flushOutbound");
        outbound = channelClass.getMethod("outboundMessages");
        Object players = serverClass.getMethod("getPlayerList").invoke(server);
        players.getClass().getMethod("placeNewPlayer", connectionClass, playerClass, cookieClass)
                .invoke(players, connection, handle, cookie);
    }

    Player player() {
        return Bukkit.getPlayer(id);
    }

    /** What the connection does for a real player every tick. */
    void tick() throws ReflectiveOperationException {
        doTick.invoke(handle);
        flush.invoke(channel);
        ((Queue<?>) outbound.invoke(channel)).clear();
    }

    void remove() throws ReflectiveOperationException {
        Object players = server.getClass().getMethod("getPlayerList").invoke(server);
        players.getClass().getMethod("remove", handle.getClass()).invoke(players, handle);
    }

    /** Clicks a slot of the open menu. */
    void click(int slot, ClickType type) {
        Bukkit.getPluginManager().callEvent(new InventoryClickEvent(player().getOpenInventory(),
                InventoryType.SlotType.CONTAINER, slot, type, InventoryAction.PICKUP_ALL));
    }

    /** One tick of moving about in a match: fetch a gold barrel if there is one, otherwise fight the nearest mob. */
    void act(TowerDefense plugin, Match match, String arena, int tick) {
        Player player = player();
        player.setFlying(true);
        if (tick % 5 == 0 && collectBarrel(plugin, player, arena)) return;
        Mob target = nearestMob(match, arena, player.getLocation());
        if (target == null) return;
        moveTowards(player, target.getEyeLocation(), SWORD_REACH - 0.6);
        if (tick < nextHit || player.getEyeLocation().distance(target.getEyeLocation()) > SWORD_REACH) return;
        if (!holdSword(player) || player.getAttackCooldown() < 1f) return;
        player.attack(target);
        player.swingMainHand();
        nextHit = tick + PAUSE_BETWEEN_HITS;
    }

    private static Mob nearestMob(Match match, String arena, Location from) {
        Mob best = null;
        double bestDistance = Double.MAX_VALUE;
        for (TDMob mob : match.getActiveMobs()) {
            Mob entity = mob.getEntity();
            if (!arena.equals(mob.getArena()) || !entity.isValid() || entity.isDead() || entity.isInvisible()) continue;
            double distance = entity.getLocation().distanceSquared(from);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = entity;
            }
        }
        return best;
    }

    /** Runs every fifth tick. Returns true while there is a barrel to fetch. */
    private boolean collectBarrel(TowerDefense plugin, Player player, String arena) {
        for (Interaction barrel : player.getWorld().getEntitiesByClass(Interaction.class)) {
            if (!plugin.getTowerManager().isGoldBarrel(barrel)) continue;
            String plot = barrel.getPersistentDataContainer().get(new NamespacedKey(plugin, "td_gold_barrel_plot"), PersistentDataType.STRING);
            if (plot == null || !arena.equals(plugin.getPlotConfigManager().getPlotArena(plot))) continue;
            Location at = barrel.getLocation().add(0, 0.6, 0);
            for (int i = 0; i < 5; i++) moveTowards(player, at, 2.0);
            if (player.getEyeLocation().distance(at) <= 3.0) {
                Bukkit.getPluginManager().callEvent(new PlayerInteractEntityEvent(player, barrel));
            }
            return true;
        }
        return false;
    }

    private static void moveTowards(Player player, Location aim, double stopAt) {
        Location at = player.getLocation();
        Vector way = aim.toVector().subtract(player.getEyeLocation().toVector());
        double distance = way.length();
        if (distance > 0.01) at.setDirection(way);
        if (distance > stopAt) at.add(way.multiply(Math.min(FLY_SPEED, distance - stopAt) / distance));
        at.setY(Math.max(at.getY(), aim.getY() - 1.0));
        player.teleport(at);
    }

    private static boolean holdSword(Player player) {
        for (int slot = 0; slot < 9; slot++) {
            ItemStack item = player.getInventory().getItem(slot);
            if (item == null || !item.getType().name().endsWith("_SWORD")) continue;
            if (player.getInventory().getHeldItemSlot() != slot) player.getInventory().setHeldItemSlot(slot);
            return true;
        }
        return false;
    }
}
