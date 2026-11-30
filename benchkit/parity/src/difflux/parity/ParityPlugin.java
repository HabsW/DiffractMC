package difflux.parity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockGrowEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityBreedEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityTransformEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryPickupItemEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

/** Counts gameplay outcomes over the run; writes {@code -Dparity.out} on disable. */
public final class ParityPlugin extends JavaPlugin implements Listener {
    private final Map<String, LongAdder> counts = new ConcurrentHashMap<>();
    private long ticks;
    private static final boolean WHERE = Boolean.getBoolean("parity.where");

    private void inc(final String key, final long n) {
        this.counts.computeIfAbsent(key, k -> new LongAdder()).add(n);
    }

    private Contraptions contraptions;

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
        if (Boolean.getBoolean("parity.contraptions")) {
            this.contraptions = new Contraptions(this, Bukkit.getWorlds().get(0));
            Bukkit.getScheduler().runTask(this, this.contraptions::buildAll);
        }
        Bukkit.getScheduler().runTaskTimer(this, () -> this.ticks++, 1L, 1L);
    }

    @Override
    public void onDisable() {
        final String out = System.getProperty("parity.out");
        if (out == null) return;
        final TreeMap<String, Long> sorted = new TreeMap<>();
        this.counts.forEach((k, v) -> sorted.put(k, v.sum()));
        if (this.contraptions != null) {
            this.contraptions.dumpContainers(sorted);
        }
        for (final World w : Bukkit.getWorlds()) {
            for (final Entity e : w.getEntities()) {
                sorted.merge("alive." + w.getEnvironment() + "." + e.getType(), 1L, Long::sum);
            }
        }
        final StringBuilder sb = new StringBuilder("ticks\t" + this.ticks + "\n");
        sorted.forEach((k, v) -> sb.append(k).append('\t').append(v).append('\n'));
        try {
            Files.writeString(Path.of(out), sb.toString());
        } catch (final IOException ex) {
            getLogger().warning("parity: " + ex);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void spawn(final CreatureSpawnEvent e) {
        inc("spawn." + e.getSpawnReason() + "." + e.getEntityType(), 1);
        if (this.contraptions != null) {
            final int site = Contraptions.siteOf(e.getLocation());
            if (site >= 0) {
                inc("site" + site + ".spawn." + e.getSpawnReason() + "." + e.getEntityType(), 1);
                if (e.getEntityType() == org.bukkit.entity.EntityType.IRON_GOLEM) {
                    this.counts.computeIfAbsent("site" + site + ".golem.firstTick", k -> { final LongAdder a = new LongAdder(); a.add(this.ticks); return a; });
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void death(final EntityDeathEvent e) {
        inc("death." + e.getEntityType(), 1);
        final org.bukkit.event.entity.EntityDamageEvent last = e.getEntity().getLastDamageCause();
        final String cause = last == null ? "NONE" : last.getCause().toString()
                + (last instanceof org.bukkit.event.entity.EntityDamageByEntityEvent by ? "." + by.getDamager().getType() : "");
        final org.bukkit.Location l = e.getEntity().getLocation();
        final String where = (Math.abs(l.getBlockX()) < 200 && Math.abs(l.getBlockZ()) < 200) ? "town" : "away";
        inc("deathcause." + e.getEntityType() + "." + cause + "." + where, 1);
        if (this.contraptions != null) {
            final int site = Contraptions.siteOf(e.getEntity().getLocation());
            if (site >= 0) inc("site" + site + ".death." + e.getEntityType() + "." + cause, 1);
        }
        for (final ItemStack it : e.getDrops()) inc("drop." + it.getType(), it.getAmount());
        inc("xp.death", e.getDroppedExp());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void hopperPickup(final InventoryPickupItemEvent e) {
        inc("pickup." + e.getItem().getItemStack().getType(), e.getItem().getItemStack().getAmount());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void move(final InventoryMoveItemEvent e) {
        inc("move.items", e.getItem().getAmount());
        if (this.contraptions != null && e.getSource().getLocation() != null) {
            final int site = Contraptions.siteOf(e.getSource().getLocation());
            if (site >= 0) inc("site" + site + ".move." + e.getItem().getType(), e.getItem().getAmount());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void grow(final BlockGrowEvent e) {
        inc("grow." + e.getNewState().getType(), 1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void itemSpawn(final ItemSpawnEvent e) {
        inc("item." + e.getEntity().getItemStack().getType(), e.getEntity().getItemStack().getAmount());
        if (this.contraptions != null) {
            final int site = Contraptions.siteOf(e.getLocation());
            if (site >= 0) inc("site" + site + ".item." + e.getEntity().getItemStack().getType(), e.getEntity().getItemStack().getAmount());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void chunkLoad(final org.bukkit.event.world.ChunkLoadEvent e) {
        inc("chunk.load." + e.getWorld().getEnvironment(), 1);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void chunkUnload(final org.bukkit.event.world.ChunkUnloadEvent e) {
        inc("chunk.unload." + e.getWorld().getEnvironment(), 1);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void removed(final org.bukkit.event.entity.EntityRemoveEvent e) {
        if (e.getEntity() instanceof org.bukkit.entity.Mob) inc("remove." + e.getCause() + "." + e.getEntityType(), 1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void breed(final EntityBreedEvent e) {
        inc("breed." + e.getEntityType(), 1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void transform(final EntityTransformEvent e) {
        inc("transform." + e.getTransformReason() + "." + e.getEntityType(), 1);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void explode(final EntityExplodeEvent e) {
        inc("explode." + e.getEntityType(), 1);
        inc("explode.blocks", e.blockList().size());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void redstone(final BlockRedstoneEvent e) {
        inc("redstone.changes", 1);
        inc("redstone." + e.getBlock().getType() + (e.getNewCurrent() > 0 ? ".on" : ".off"), 1);
        if (WHERE && e.getBlock().getType() == org.bukkit.Material.SCULK_SENSOR) inc("where.sculk." + (e.getBlock().getX() >> 4) + "." + (e.getBlock().getZ() >> 4), 1);
        if (this.contraptions != null) {
            final int site = Contraptions.siteOf(e.getBlock().getLocation());
            if (site >= 0) inc("site" + site + ".redstone." + e.getBlock().getType() + "." + e.getNewCurrent(), 1);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void form(final org.bukkit.event.block.BlockFormEvent e) {
        if (this.contraptions != null) {
            final int site = Contraptions.siteOf(e.getBlock().getLocation());
            if (site >= 0) inc("site" + site + ".form." + e.getNewState().getType(), 1);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void piston(final BlockPistonExtendEvent e) {
        inc("piston.extend", 1);
        if (this.contraptions != null) {
            final int site = Contraptions.siteOf(e.getBlock().getLocation());
            if (site >= 0) inc("site" + site + ".piston.extend", 1);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void flow(final BlockFromToEvent e) {
        inc("fluid.flow", 1);
        if (WHERE) inc("where.flow." + e.getBlock().getWorld().getEnvironment() + "." + (e.getBlock().getX() >> 4) + "." + (e.getBlock().getZ() >> 4), 1);
        if (this.contraptions != null) {
            final int site = Contraptions.siteOf(e.getBlock().getLocation());
            if (site >= 0) inc("site" + site + ".flow." + e.getBlock().getType(), 1);
        }
    }
}
