package difflux.timing;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Dispenser;
import org.bukkit.entity.Entity;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Builds timing-sensitive rigs at far-apart sites (separate islands) and writes what each rig looks like at the end of
 * every tick to {@code -Dtiming.out}. Nothing random is recorded, so two correct servers give the same file.
 */
public final class TimingPlugin extends JavaPlugin implements Listener {
    private static final int[][] SITES = {{0, 0}, {512, 0}, {0, 512}, {-512, -512}, {1024, 1024}};
    private static final int Y = -60, BUILD = 60, START = 200, LENGTH = 120;

    private final StringBuilder out = new StringBuilder();
    private final List<Rig> rigs = new ArrayList<>();
    private World w;
    private int tick;

    private final class Rig {
        final String name;
        final int x, z;
        final List<int[]> watch = new ArrayList<>();
        Runnable trigger = () -> { };
        int delay;
        Runnable trigger2;
        int delay2;

        Rig(final String name, final int x, final int z) {
            this.name = name;
            this.x = x;
            this.z = z;
        }

        Block b(final int dx, final int dy, final int dz) {
            return TimingPlugin.this.w.getBlockAt(this.x + dx, Y + dy, this.z + dz);
        }

        void set(final int dx, final int dy, final int dz, final String data) {
            this.b(dx, dy, dz).setBlockData(Bukkit.createBlockData(data), true);
        }

        void watch(final int dx, final int dy, final int dz) {
            this.watch.add(new int[]{dx, dy, dz});
        }

        String state() {
            final StringBuilder s = new StringBuilder();
            for (final int[] p : this.watch) {
                final String d = this.b(p[0], p[1], p[2]).getBlockData().getAsString();
                s.append(d.startsWith("minecraft:") ? d.substring(10) : d).append(' ');
            }
            final List<String> ents = new ArrayList<>();
            for (final Entity e : TimingPlugin.this.w.getNearbyEntities(this.b(3, 2, 0).getLocation(), 7.0, 12.0, 3.4)) {
                ents.add(e.getType() + ":age" + e.getTicksLived()
                        + (e instanceof TNTPrimed t ? ":fuse" + t.getFuseTicks() : "")
                        + (e.getType() == org.bukkit.entity.EntityType.ITEM || e instanceof TNTPrimed ? "" : // random sideways motion
                         String.format(Locale.ROOT, ":y%.4f", e.getLocation().getY())));
            }
            ents.sort(null);
            return s.append(ents).toString();
        }
    }

    @Override
    public void onEnable() {
        this.w = Bukkit.getWorlds().get(0);
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, this::tickStart, 1L, 1L);
    }

    private void tickStart() {
        this.tick++;
        if (this.tick == 1) {
            this.w.setDifficulty(org.bukkit.Difficulty.PEACEFUL);
            for (final int[] s : SITES) {
                for (int cx = (s[0] >> 4) - 2; cx <= (s[0] >> 4) + 6; cx++) {
                    for (int cz = (s[1] >> 4) - 2; cz <= (s[1] >> 4) + 10; cz++) {
                        this.w.getChunkAt(cx, cz).setForceLoaded(true);
                    }
                }
            }
        }
        if (this.tick == BUILD) {
            for (int i = 0; i < SITES.length; i++) {
                this.build(i, SITES[i][0], SITES[i][1]);
            }
        }
        for (final Rig r : this.rigs) {
            if (this.tick == START + r.delay) {
                r.trigger.run();
            }
            if (r.trigger2 != null && this.tick == START + r.delay2) {
                r.trigger2.run();
            }
        }
        if (this.tick == START + 60) { // before any TNT explodes (the blast is random)
            for (final TNTPrimed t : this.w.getEntitiesByClass(TNTPrimed.class)) {
                t.remove();
            }
        }
    }

    private Rig rig(final int site, final String name, final int x, final int z) {
        final Rig r = new Rig("s" + site + "." + name, x, z);
        this.rigs.add(r);
        return r;
    }

    private void build(final int site, final int ox, final int oz) {
        int row = 0;
        // repeater (a scheduled block tick) powers a piston that pushes two blocks
        for (int d = 1; d <= 4; d++) {
            final Rig r = this.rig(site, "piston.rep" + d, ox, oz + 10 * row++);
            r.set(1, 0, 0, "repeater[facing=west,delay=" + d + "]");
            r.set(2, 0, 0, "piston[facing=east]");
            r.set(3, 0, 0, "stone");
            r.set(4, 0, 0, "stone");
            for (int x = 2; x <= 6; x++) r.watch(x, 0, 0);
            r.trigger = () -> r.set(0, 0, 0, "redstone_block");
        }
        // plugin places power next to a piston: block event the same tick; power removed 0..4 ticks later (sticky)
        for (int d = 1; d <= 5; d++) {
            final Rig r = this.rig(site, "sticky.pulse" + d, ox, oz + 10 * row++);
            r.set(2, 0, 0, "sticky_piston[facing=east]");
            r.set(3, 0, 0, "stone");
            for (int x = 2; x <= 5; x++) r.watch(x, 0, 0);
            r.trigger = () -> r.set(1, 0, 0, "redstone_block");
            r.delay2 = d;
            r.trigger2 = () -> r.set(1, 0, 0, "air");
        }
        // observer pulse (2 ticks, scheduled block ticks) into a sticky piston
        {
            final Rig r = this.rig(site, "observer.sticky", ox, oz + 10 * row++);
            r.set(1, 0, 0, "observer[facing=west]");
            r.set(2, 0, 0, "sticky_piston[facing=east]");
            r.set(3, 0, 0, "stone");
            for (int x = 1; x <= 5; x++) r.watch(x, 0, 0);
            r.trigger = () -> r.set(0, 0, 0, "gold_block");
        }
        // a pushed block cuts a dust line when it lands (block-entity step): the piston on that line retracts then,
        // started 0..5 ticks before
        for (int d = 0; d <= 5; d++) {
            final Rig r = this.rig(site, "cut" + d, ox, oz + 10 * row++);
            r.set(2, 0, 0, "redstone_wire");
            r.set(3, 0, 0, "stone");
            r.set(3, 1, 0, "redstone_wire");
            r.set(4, 1, 0, "sticky_piston[facing=east]");
            r.set(5, 1, 0, "stone");
            // the cutter pushes a block from z=2 to z=1... onto (2,1,0)
            r.set(2, 1, 2, "piston[facing=north]");
            r.set(2, 1, 1, "stone");
            for (int x = 4; x <= 7; x++) r.watch(x, 1, 0);
            r.watch(2, 1, 0);
            r.watch(3, 1, 0);
            r.trigger = () -> r.set(1, 0, 0, "redstone_block");
            r.delay = 6 - d;
            r.trigger2 = () -> r.set(2, 1, 3, "redstone_block");
            r.delay2 = 5;
        }
        // repeater lights TNT; repeater makes sand fall (sticky piston pulls its support); repeater fires a dispenser
        {
            final Rig r = this.rig(site, "tnt", ox, oz + 10 * row++);
            r.set(1, 0, 0, "repeater[facing=west,delay=2]");
            r.set(2, 0, 0, "tnt");
            r.watch(2, 0, 0);
            r.trigger = () -> r.set(0, 0, 0, "redstone_block");
        }
        {
            final Rig r = this.rig(site, "sand", ox, oz + 10 * row++);
            r.set(4, 0, 0, "stone");
            r.set(4, 5, 0, "stone");
            r.set(4, 6, 0, "sand");
            r.watch(4, 1, 0);
            r.watch(4, 6, 0);
            r.trigger = () -> r.set(4, 5, 0, "air"); // sand schedules its fall check (a block tick)
        }
        {
            final Rig r = this.rig(site, "dispenser", ox, oz + 10 * row++);
            r.set(1, 0, 0, "repeater[facing=west,delay=1]");
            r.set(2, 0, 0, "dispenser[facing=east]");
            ((Dispenser) r.b(2, 0, 0).getState()).getInventory().addItem(new ItemStack(Material.STICK, 8));
            r.watch(2, 0, 0);
            r.trigger = () -> r.set(0, 0, 0, "redstone_block");
        }
    }

    @EventHandler
    public void tickEnd(final ServerTickEndEvent e) {
        if (this.tick < START - 1 || this.tick > START + LENGTH) {
            return;
        }
        for (final Rig r : this.rigs) {
            this.out.append(this.tick - START).append('\t').append(r.name).append('\t').append(r.state()).append('\n');
        }
        if (this.tick == START + LENGTH) {
            try {
                Files.writeString(Path.of(System.getProperty("timing.out")), this.out.toString());
            } catch (final IOException ex) {
                this.getLogger().warning("timing: " + ex);
            }
            this.getLogger().info("timing: done");
        }
    }
}
