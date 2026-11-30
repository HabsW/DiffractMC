package difflux.parity;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

/**
 * Deterministic redstone/hopper contraptions for exact parity (no randomness involved): built at every site in a
 * superflat world, chunks force-loaded. Sites far apart become separate islands on Difflux; two sites 48 blocks
 * apart share one island.
 */
final class Contraptions {
    static final int[][] SITES = {{0, 0}, {48, 0}, {512, 0}, {0, 512}, {-512, -512}, {1024, 1024}};
    static final int Y = -60; // superflat surface is -61 (grass at -61): build on -60

    private final World w;
    private final Plugin plugin;
    private int ox, oz;

    Contraptions(final Plugin plugin, final World w) {
        this.plugin = plugin;
        this.w = w;
    }

    static int siteOf(final Location l) {
        int best = -1;
        double bd = Double.MAX_VALUE;
        for (int i = 0; i < SITES.length; i++) {
            final double dx = l.getX() - SITES[i][0], dz = l.getZ() - SITES[i][1];
            final double d = dx * dx + dz * dz;
            if (d < bd) {
                bd = d;
                best = i;
            }
        }
        return bd < 64 * 64 ? best : -1;
    }

    void buildAll() {
        if (Boolean.getBoolean("parity.farms") && !Boolean.getBoolean("parity.ironfarm")) {
            this.w.setDifficulty(org.bukkit.Difficulty.PEACEFUL); // only spawner mobs: no creepers near the contraptions
        }
        for (final int[] s : SITES) {
            for (int cx = (s[0] >> 4) - 2; cx <= (s[0] >> 4) + 2; cx++) {
                for (int cz = (s[1] >> 4) - 2; cz <= (s[1] >> 4) + 2; cz++) {
                    this.w.getChunkAt(cx, cz).setForceLoaded(true);
                }
            }
        }
        for (final int[] s : SITES) {
            this.ox = s[0];
            this.oz = s[1];
            this.repeaterClock(0, 0);
            this.hopperRing(0, 12);
            this.observerClock(12, 0);
            this.dispenserLine(12, 12);
            this.comparatorClock(-12, 0);
            this.fluidPiston(-12, 12);
            this.waterFall(24, 0);
            if (Boolean.getBoolean("parity.farms")) {
                this.crammingSpawner(24, 12);
                this.crammingSpawner(28, 12);
            }
            if (Boolean.getBoolean("parity.ironfarm")) {
                this.ironFarm(0, -40);
            }
        }
    }

    private Block b(final int x, final int y, final int z) {
        return this.w.getBlockAt(this.ox + x, Y + y, this.oz + z);
    }

    private void set(final int x, final int y, final int z, final Material m) {
        this.b(x, y, z).setType(m, false);
    }

    private void set(final int x, final int y, final int z, final String data, final boolean physics) {
        this.b(x, y, z).setBlockData(Bukkit.createBlockData(data), physics);
    }

    /** 4-repeater ring (delay 4) with a dust tap into a 12-lamp row; seeded with one pulse. */
    private void repeaterClock(final int x0, final int z0) {
        final int kx = x0 + 1, kz = z0 + 1;
        this.set(kx, 0, kz, "minecraft:repeater[facing=west,delay=4]", false);
        this.set(kx + 1, 0, kz, "minecraft:redstone_wire", false);
        this.set(kx + 1, 0, kz + 1, "minecraft:repeater[facing=north,delay=4]", false);
        this.set(kx + 1, 0, kz + 2, "minecraft:redstone_wire", false);
        this.set(kx, 0, kz + 2, "minecraft:repeater[facing=east,delay=4]", false);
        this.set(kx - 1, 0, kz + 2, "minecraft:redstone_wire", false);
        this.set(kx - 1, 0, kz + 1, "minecraft:repeater[facing=south,delay=4]", false);
        this.set(kx - 1, 0, kz, "minecraft:redstone_wire", false);
        for (int x = kx + 2; x < kx + 14; x++) {
            this.set(x, 0, kz, "minecraft:redstone_wire", false);
            this.set(x, 0, kz + 1, Material.REDSTONE_LAMP);
        }
        final Block seed = this.b(kx - 1, 1, kz);
        seed.setType(Material.REDSTONE_BLOCK, true);
        Bukkit.getScheduler().runTaskLater(this.plugin, () -> seed.setType(Material.AIR, true), 3L);
    }

    /** 12-hopper ring with items and a comparator -> lamp tap. */
    private void hopperRing(final int x0, final int z0) {
        final int[][] ring = new int[12][];
        int k = 0;
        for (int i = 0; i < 3; i++) ring[k++] = new int[]{x0 + i, z0, 'E'};
        for (int i = 0; i < 3; i++) ring[k++] = new int[]{x0 + 3, z0 + i, 'S'};
        for (int i = 0; i < 3; i++) ring[k++] = new int[]{x0 + 3 - i, z0 + 3, 'W'};
        for (int i = 0; i < 3; i++) ring[k++] = new int[]{x0, z0 + 3 - i, 'N'};
        for (final int[] h : ring) {
            final String face = switch (h[2]) { case 'E' -> "east"; case 'S' -> "south"; case 'W' -> "west"; default -> "north"; };
            this.set(h[0], 0, h[1], "minecraft:hopper[facing=" + face + "]", false);
        }
        final BlockState st = this.b(ring[0][0], 0, ring[0][1]).getState(false);
        if (st instanceof Container c) {
            c.getInventory().addItem(new ItemStack(Material.COBBLESTONE, 64), new ItemStack(Material.IRON_INGOT, 40));
        }
        final BlockState st2 = this.b(ring[6][0], 0, ring[6][1]).getState(false);
        if (st2 instanceof Container c) {
            c.getInventory().addItem(new ItemStack(Material.OAK_LOG, 17));
        }
        final int[] tap = ring[1];
        this.set(tap[0], 0, tap[1] - 1, "minecraft:comparator[facing=south]", false);
        this.set(tap[0], 0, tap[1] - 2, "minecraft:redstone_wire", false);
        this.set(tap[0], 0, tap[1] - 3, Material.REDSTONE_LAMP);
    }

    /** Two observers facing each other (fast clock) driving a sticky piston that pushes a block back and forth. */
    private void observerClock(final int x0, final int z0) {
        this.set(x0, 0, z0, "minecraft:observer[facing=east]", false);
        this.set(x0 + 1, 0, z0, "minecraft:observer[facing=west]", false);
        this.set(x0, 0, z0 + 1, "minecraft:redstone_wire", false);
        this.set(x0, 0, z0 + 2, "minecraft:sticky_piston[facing=south]", false);
        this.set(x0, 0, z0 + 3, Material.SLIME_BLOCK);
        this.b(x0 + 1, 0, z0).setBlockData(Bukkit.createBlockData("minecraft:observer[facing=west]"), true); // start it
    }

    /** Clocked dropper line: a repeater clock fires a dropper into a hopper chain ending in a chest. */
    private void dispenserLine(final int x0, final int z0) {
        this.set(x0, 0, z0, "minecraft:dropper[facing=east]", false);
        final BlockState st = this.b(x0, 0, z0).getState(false);
        if (st instanceof Container c) {
            for (int i = 0; i < 9; i++) c.getInventory().addItem(new ItemStack(Material.STONE, 64));
        }
        this.set(x0 + 1, 0, z0, "minecraft:hopper[facing=east]", false);
        this.set(x0 + 2, 0, z0, "minecraft:hopper[facing=east]", false);
        this.set(x0 + 3, 0, z0, Material.CHEST);
        // 2-repeater clock under the dropper
        this.set(x0, -1, z0 + 1, Material.STONE);
        this.set(x0 - 1, 0, z0, "minecraft:repeater[facing=east,delay=2]", false);
        this.set(x0 - 2, 0, z0, "minecraft:redstone_wire", false);
        this.set(x0 - 2, 0, z0 + 1, "minecraft:repeater[facing=north,delay=2]", false);
        this.set(x0 - 2, 0, z0 + 2, "minecraft:redstone_wire", false);
        this.set(x0 - 1, 0, z0 + 2, "minecraft:repeater[facing=west,delay=2]", false);
        this.set(x0, 0, z0 + 2, "minecraft:redstone_wire", false);
        this.set(x0, 0, z0 + 1, "minecraft:repeater[facing=north,delay=2]", false);
        final Block seed = this.b(x0 - 2, 1, z0);
        seed.setType(Material.REDSTONE_BLOCK, true);
        Bukkit.getScheduler().runTaskLater(this.plugin, () -> seed.setType(Material.AIR, true), 3L);
    }

    /** Comparator subtraction clock (comparator in subtract mode feeding back through dust). */
    private void comparatorClock(final int x0, final int z0) {
        this.set(x0, 0, z0, "minecraft:comparator[facing=west,mode=subtract]", false);
        this.set(x0 + 1, 0, z0, "minecraft:redstone_wire", false);
        this.set(x0 + 1, 0, z0 + 1, "minecraft:redstone_wire", false);
        this.set(x0, 0, z0 + 1, "minecraft:redstone_wire", false);
        this.set(x0 - 1, 0, z0, "minecraft:redstone_wire", false);
        this.set(x0 - 1, 0, z0 + 1, "minecraft:redstone_wire", false);
        for (int x = x0 - 2; x > x0 - 8; x--) {
            this.set(x, 0, z0, "minecraft:redstone_wire", false);
        }
        this.set(x0 - 8, 0, z0, Material.REDSTONE_LAMP);
        final Block seed = this.b(x0 - 1, 1, z0 + 1);
        seed.setType(Material.REDSTONE_BLOCK, true);
        Bukkit.getScheduler().runTaskLater(this.plugin, () -> seed.setType(Material.AIR, true), 3L);
    }

    /** Observer clock pushing a block in and out of a flowing water channel: deterministic flow updates. */
    private void fluidPiston(final int x0, final int z0) {
        for (int x = x0; x < x0 + 8; x++) {
            this.set(x, -1, z0 + 2, Material.STONE);
            this.set(x, 0, z0 + 1, Material.STONE);
            this.set(x, 0, z0 + 3, Material.STONE);
        }
        this.set(x0 + 8, 0, z0 + 2, Material.STONE);
        this.b(x0, 0, z0 + 2).setType(Material.WATER, true); // source at the channel start, flows 7 blocks
        this.set(x0 + 3, 0, z0, "minecraft:piston[facing=south]", false);
        this.set(x0 + 3, 0, z0 - 1, "minecraft:observer[facing=north]", false);
        this.set(x0 + 3, 0, z0 - 2, "minecraft:observer[facing=south]", false);
        this.b(x0 + 3, 0, z0 - 2).setBlockData(Bukkit.createBlockData("minecraft:observer[facing=south]"), true);
        this.set(x0 + 3, 0, z0 + 1, Material.AIR); // piston head pushes a block into the channel at x0+3
        this.set(x0 + 3, -1, z0 + 1, Material.STONE);
    }

    /** Lava and water meeting under an observer clock that removes/replaces a barrier: obsidian/cobble forms. */
    private void waterFall(final int x0, final int z0) {
        for (int x = x0 - 1; x <= x0 + 5; x++) {
            for (int z = z0 - 1; z <= z0 + 1; z++) {
                this.set(x, -1, z, Material.STONE);
            }
        }
        this.b(x0, 0, z0).setType(Material.WATER, true);
        this.b(x0 + 4, 0, z0).setType(Material.LAVA, true);
        this.set(x0 + 2, 0, z0 + 2, "minecraft:sticky_piston[facing=north]", false);
        this.set(x0 + 2, 0, z0 + 1, Material.STONE);
        this.set(x0 + 2, 0, z0 + 3, "minecraft:redstone_wire", false);
        this.set(x0 + 1, 0, z0 + 3, "minecraft:repeater[facing=east,delay=4]", false);
        this.set(x0, 0, z0 + 3, "minecraft:redstone_wire", false);
        this.set(x0, 0, z0 + 4, "minecraft:repeater[facing=north,delay=4]", false);
        this.set(x0 + 1, 0, z0 + 4, "minecraft:redstone_wire", false);
        this.set(x0 + 2, 0, z0 + 4, "minecraft:repeater[facing=west,delay=4]", false);
        final Block seed = this.b(x0, 1, z0 + 3);
        seed.setType(Material.REDSTONE_BLOCK, true);
        Bukkit.getScheduler().runTaskLater(this.plugin, () -> seed.setType(Material.AIR, true), 3L);
    }

    /** Chicken spawner beside a 1x1 lit glass pen: chickens cram until entity cramming kills them (mob-farm proxy). */
    private void crammingSpawner(final int x0, final int z0) {
        for (int y = 0; y <= 3; y++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) {
                        continue;
                    }
                    this.set(x0 + dx, y, z0 + dz, Material.GLASS);
                }
            }
        }
        this.set(x0, 4, z0, Material.GLASS);
        this.set(x0 + 2, 0, z0, Material.GLOWSTONE);
        this.set(x0 - 2, 0, z0, Material.GLOWSTONE);
        // the spawner replaces one wall block at y=1: its 3x3x3 spawn volume contains the pen floor (y=0)
        this.set(x0 + 1, 1, z0, Material.SPAWNER);
        final BlockState st = this.b(x0 + 1, 1, z0).getState(false);
        if (st instanceof org.bukkit.block.CreatureSpawner cs) {
            cs.setSpawnedType(org.bukkit.entity.EntityType.CHICKEN);
            cs.setRequiredPlayerRange(4096);
            cs.setMaxNearbyEntities(40);
            cs.setSpawnRange(1);
            cs.setSpawnCount(4);
            cs.setMinSpawnDelay(40);
            cs.setMaxSpawnDelay(80);
            cs.setDelay(40);
            cs.update(true, false);
        }
    }

    /**
     * Iron farm trigger as in real farms: three villagers that slept recently (LAST_SLEPT set at build), each stuck in
     * a boat, and a zombie in a boat 4 blocks away with nothing in between (glass would block their line of sight).
     * Open grass around for the golem. Measures the tick of the first golem per site.
     */
    private void ironFarm(final int x0, final int z0) {
        final long now = this.w.getGameTime();
        for (int i = 0; i < 3; i++) {
            final Location at = new Location(this.w, this.ox + x0 + i * 2 + 0.5, Y, this.oz + z0 + 0.5);
            final org.bukkit.entity.Entity boat = this.w.spawn(at, org.bukkit.entity.boat.OakBoat.class);
            final org.bukkit.entity.Villager v = this.w.spawn(at, org.bukkit.entity.Villager.class);
            v.setPersistent(true);
            v.setMemory(org.bukkit.entity.memory.MemoryKey.LAST_SLEPT, now);
            boat.addPassenger(v);
        }
        final Location zat = new Location(this.w, this.ox + x0 + 2 + 0.5, Y, this.oz + z0 + 4.5);
        final org.bukkit.entity.Entity zboat = this.w.spawn(zat, org.bukkit.entity.boat.OakBoat.class);
        final org.bukkit.entity.Zombie zombie = this.w.spawn(zat, org.bukkit.entity.Zombie.class);
        zombie.setPersistent(true);
        zombie.setRemoveWhenFarAway(false);
        zombie.setShouldBurnInDay(false);
        zboat.addPassenger(zombie);
    }

    /** Site-tagged inventory totals of every container near each site. */
    void dumpContainers(final java.util.Map<String, Long> out) {
        for (int i = 0; i < SITES.length; i++) {
            this.ox = SITES[i][0];
            this.oz = SITES[i][1];
            for (int x = -16; x <= 32; x++) {
                for (int z = -4; z <= 20; z++) {
                    final Material m = this.b(x, 0, z).getType();
                    if (m == Material.OBSIDIAN || m == Material.COBBLESTONE || m == Material.STONE || m == Material.WATER || m == Material.LAVA) {
                        out.merge("site" + i + ".block." + m, 1L, Long::sum);
                    }
                    final BlockState st = this.b(x, 0, z).getState(false);
                    if (st instanceof Container c) {
                        for (final ItemStack it : c.getInventory().getContents()) {
                            if (it != null) out.merge("site" + i + ".inv." + it.getType(), (long) it.getAmount(), Long::sum);
                        }
                    }
                }
            }
        }
    }
}
