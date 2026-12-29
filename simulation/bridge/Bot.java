import com.mojang.authlib.GameProfile;
import com.pauljang.towerDefense.TowerDefense;
import com.pauljang.towerDefense.core.Match;
import com.pauljang.towerDefense.entities.TDMob;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * A server-side player with no client. It acts only in ways a person can: clicking menu items, moving at
 * flying speed, swinging a sword, shooting a bow and right-clicking gold barrels.
 */
final class Bot {

    private static final double FLY_SPEED = 0.5;    // blocks per tick; vanilla sprint-flying is about 0.54
    private static final double SWORD_REACH = 2.8;  // vanilla reach is 3
    private static final double BOW_RANGE = 12.0;

    final String name;
    final UUID id;
    String weapon = "sword"; // sword, bow or none
    private final TowerDefense td;
    private final EmbeddedChannel channel;
    private final ServerPlayer handle;
    private final List<String> chat = new ArrayList<>();

    Bot(TowerDefense td, String name) {
        this.td = td;
        this.name = name;
        this.id = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes());
        MinecraftServer server = MinecraftServer.getServer();
        GameProfile profile = new GameProfile(id, name);
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        channel = new EmbeddedChannel(connection);
        connection.channel = channel;
        CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile, false);
        handle = new ServerPlayer(server, server.overworld(), profile, cookie.clientInformation());
        server.getPlayerList().placeNewPlayer(connection, handle, cookie);
    }

    Player player() {
        return Bukkit.getPlayer(id);
    }

    /** Clicks a slot of the open menu and returns the chat messages the player got in response. */
    String click(int slot, ClickType type) {
        readChat();
        chat.clear();
        Bukkit.getPluginManager().callEvent(new InventoryClickEvent(player().getOpenInventory(),
                InventoryType.SlotType.CONTAINER, slot, type, InventoryAction.PICKUP_ALL));
        readChat();
        return String.join(" ", chat);
    }

    /** Empties the outgoing packet queue (nothing else would), keeping chat lines. */
    void readChat() {
        channel.flushOutbound(); // the server holds packets back until the end of the tick
        Object packet;
        while ((packet = channel.outboundMessages().poll()) != null) {
            if (packet instanceof ClientboundSystemChatPacket c && !c.overlay()) {
                chat.add(c.content().getString().replaceAll("§.", ""));
            }
        }
    }

    /** One tick of body control: grab a gold barrel if there is one, otherwise fight. */
    void tick(Match match, String arena, int tick) {
        handle.doTick(); // normally driven by the network connection; advances attack and bow cooldowns
        readChat();
        if (chat.size() > 50) chat.clear();
        Player p = player();
        if (p == null || p.getWorld() != match.getWorld()) return;
        p.setFlying(true);

        if (tick % 5 == 0 && collectBarrel(p, arena)) return;
        if (weapon.equals("none")) return;

        Mob target = nearestMob(match, arena, p.getLocation());
        if (target == null) return;
        boolean bow = weapon.equals("bow");
        Location aim = target.getEyeLocation();
        double distance = p.getEyeLocation().distance(aim);
        moveTowards(p, aim, bow ? BOW_RANGE - 2 : SWORD_REACH - 0.6);
        if (distance > (bow ? BOW_RANGE : SWORD_REACH)) return;

        if (!hold(p, bow)) return;
        if (bow) {
            ItemStack item = p.getInventory().getItemInMainHand();
            if (!p.hasCooldown(item.getType())) {
                Bukkit.getPluginManager().callEvent(
                        new PlayerInteractEvent(p, Action.RIGHT_CLICK_AIR, item, null, BlockFace.SELF));
            }
        } else if (handle.getAttackStrengthScale(0f) >= 1f) {
            p.attack(target);
        }
    }

    private static Mob nearestMob(Match match, String arena, Location from) {
        Mob best = null;
        double bestDistance = Double.MAX_VALUE;
        for (TDMob mob : match.getActiveMobs()) {
            Mob entity = mob.getEntity();
            if (!arena.equals(mob.getArena()) || !entity.isValid() || entity.isDead()) continue;
            double d = entity.getLocation().distanceSquared(from);
            if (d < bestDistance) {
                bestDistance = d;
                best = entity;
            }
        }
        return best;
    }

    private boolean collectBarrel(Player p, String arena) {
        for (Interaction barrel : p.getWorld().getEntitiesByClass(Interaction.class)) {
            if (!td.getTowerManager().isGoldBarrel(barrel)) continue;
            String plot = barrel.getPersistentDataContainer().get(
                    new NamespacedKey(td, "td_gold_barrel_plot"), PersistentDataType.STRING);
            if (plot == null || !arena.equals(td.getPlotConfigManager().getPlotArena(plot))) continue;
            Location at = barrel.getLocation().add(0, 0.6, 0);
            for (int i = 0; i < 5; i++) moveTowards(p, at, 2.0); // this runs every fifth tick
            if (p.getEyeLocation().distance(at) <= 3.0) {
                Bukkit.getPluginManager().callEvent(new PlayerInteractEntityEvent(p, barrel));
            }
            return true;
        }
        return false;
    }

    private static void moveTowards(Player p, Location aim, double stopAt) {
        Location at = p.getLocation();
        Vector way = aim.toVector().subtract(p.getEyeLocation().toVector());
        double distance = way.length();
        if (distance > 0.01) at.setDirection(way);
        if (distance > stopAt) at.add(way.multiply(Math.min(FLY_SPEED, distance - stopAt) / distance));
        at.setY(Math.max(at.getY(), aim.getY() - 1.0));
        p.teleport(at);
    }

    /** Selects the sword or bow in the hotbar. */
    private static boolean hold(Player p, boolean bow) {
        for (int slot = 0; slot < 9; slot++) {
            ItemStack item = p.getInventory().getItem(slot);
            if (item == null) continue;
            Material type = item.getType();
            boolean match = bow ? type == Material.BOW || type == Material.CROSSBOW : type.name().endsWith("_SWORD");
            if (!match) continue;
            if (p.getInventory().getHeldItemSlot() != slot) p.getInventory().setHeldItemSlot(slot);
            return true;
        }
        return false;
    }
}
