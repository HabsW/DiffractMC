package diffluence.benchplugin;

import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.block.Furnace;
import org.bukkit.block.data.Ageable;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Chicken;
import org.bukkit.entity.Cow;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Sheep;
import org.bukkit.entity.Villager;
import org.bukkit.entity.Zombie;
import org.bukkit.inventory.ItemStack;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;

/** Builds and describes the "busy survival town" fixture. Deterministic given the world seed. */
final class Fixture {
    final BenchPlugin plugin;
    final World w;
    int cx, y0, cz;
    final List<int[]> afk = new ArrayList<>();
    final List<int[]> bases = new ArrayList<>();
    final SplittableRandom rnd = new SplittableRandom(42);

    Fixture(BenchPlugin plugin, World w) {
        this.plugin = plugin;
        this.w = w;
    }

    Path layoutFile() {
        return w.getWorldFolder().toPath().resolve("bench-layout.properties");
    }

    void loadLayout() {
        Properties p = new Properties();
        try (var in = Files.newBufferedReader(layoutFile())) {
            p.load(in);
        } catch (IOException e) {
            plugin.getLogger().warning("bench: no layout file; placement uses spawn");
            Location s = w.getSpawnLocation();
            cx = s.getBlockX(); y0 = s.getBlockY(); cz = s.getBlockZ();
            return;
        }
        cx = Integer.parseInt(p.getProperty("cx"));
        y0 = Integer.parseInt(p.getProperty("y0"));
        cz = Integer.parseInt(p.getProperty("cz"));
        for (String s : p.getProperty("afk", "").split(";")) if (!s.isBlank()) afk.add(parse(s));
        for (String s : p.getProperty("bases", "").split(";")) if (!s.isBlank()) bases.add(parse(s));
        plugin.getLogger().info("bench: layout center=" + cx + "," + y0 + "," + cz + " afk=" + afk.size() + " bases=" + bases.size());
    }

    static int[] parse(String s) {
        String[] a = s.split(",");
        return new int[]{Integer.parseInt(a[0]), Integer.parseInt(a[1]), Integer.parseInt(a[2])};
    }

    void saveLayout() {
        Properties p = new Properties();
        p.setProperty("cx", "" + cx);
        p.setProperty("y0", "" + y0);
        p.setProperty("cz", "" + cz);
        p.setProperty("afk", join(afk));
        p.setProperty("bases", join(bases));
        try (var o = Files.newBufferedWriter(layoutFile())) {
            p.store(o, "diffluence benchkit busy-town layout");
        } catch (IOException e) {
            plugin.getLogger().severe("bench: layout write failed " + e);
        }
    }

    static String join(List<int[]> l) {
        StringBuilder sb = new StringBuilder();
        for (int[] v : l) sb.append(v[0]).append(',').append(v[1]).append(',').append(v[2]).append(';');
        return sb.toString();
    }

    /** Column (x, z) of a bot whose place needs terrain height, or null for roles with a fixed spot. */
    int[] columnFor(String name) {
        if (name.length() < 2) return null;
        int idx;
        try {
            idx = Integer.parseInt(name.substring(1));
        } catch (NumberFormatException e) {
            return null;
        }
        SplittableRandom r = new SplittableRandom(name.hashCode());
        switch (name.charAt(0)) {
            case 't' -> {
                int x = cx + r.nextInt(-56, 57), z = cz + r.nextInt(-56, 57);
                return new int[]{x, z};
            }
            case 'e' -> {
                double ang = idx * 2.39996, rad = 300 + (idx % 10) * 60;
                return new int[]{(int) (cx + Math.cos(ang) * rad), (int) (cz + Math.sin(ang) * rad)};
            }
            case 's' -> { // spread SMP: one player per far-apart base, 10 per row, 768 blocks apart
                final int sp = Integer.getInteger("bench.spread", 768); // Folia needs >= 2048 to keep bases in separate regions
                final int per = Math.max(1, Integer.getInteger("bench.perBase", 1)); // players per base
                final int base = idx / per, k = idx % per;
                int x = cx + 2048 + (base % 10) * sp, z = cz - 3456 + (base / 10) * sp;
                if (per > 1) { x += (k % 5) * 12 - 24; z += (k / 5) * 12 - 12; }
                return new int[]{x, z};
            }
            default -> {
                return null;
            }
        }
    }

    /** Where a bot with this name should stand (null = leave at spawn). */
    Location placeFor(String name) {
        int[] c = columnFor(name);
        if (c != null) return top(c[0], c[1]);
        if (name.length() < 2) return null;
        int idx;
        try {
            idx = Integer.parseInt(name.substring(1));
        } catch (NumberFormatException e) {
            return null;
        }
        switch (name.charAt(0)) {
            case 'a' -> {
                if (afk.isEmpty()) return null;
                int[] s = afk.get(idx % afk.size());
                return new Location(w, s[0] + 0.5 + (idx / afk.size()) * 1.0, s[1], s[2] + 0.5);
            }
            case 'b' -> {
                if (bases.isEmpty()) return null;
                int[] s = bases.get(idx % bases.size());
                return new Location(w, s[0] + 0.5, s[1], s[2] + 0.5);
            }
            default -> {
                return null;
            }
        }
    }

    Location top(int x, int z) {
        w.getChunkAt(x >> 4, z >> 4);
        return new Location(w, x + 0.5, w.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING) + 1, z + 0.5);
    }

    // ---------------------------------------------------------------- building

    void set(int x, int y, int z, Material m) {
        w.getBlockAt(cx + x, y0 + y, cz + z).setType(m, false);
    }

    void setP(int x, int y, int z, Material m) {
        w.getBlockAt(cx + x, y0 + y, cz + z).setType(m, true);
    }

    void set(int x, int y, int z, String data, boolean physics) {
        w.getBlockAt(cx + x, y0 + y, cz + z).setBlockData(Bukkit.createBlockData(data), physics);
    }

    Block b(int x, int y, int z) {
        return w.getBlockAt(cx + x, y0 + y, cz + z);
    }

    Location loc(double x, double y, double z) {
        return new Location(w, cx + x, y0 + y, cz + z);
    }

    void buildAll() {
        Location s = w.getSpawnLocation();
        cx = s.getBlockX();
        cz = s.getBlockZ();
        for (int dx = -9; dx <= 9; dx++) for (int dz = -9; dz <= 9; dz++) w.getChunkAt((cx >> 4) + dx, (cz >> 4) + dz);
        y0 = Math.max(w.getSeaLevel() + 2, w.getHighestBlockYAt(cx, cz, HeightMap.MOTION_BLOCKING_NO_LEAVES) + 1);
        plugin.getLogger().info("bench: building town at " + cx + "," + y0 + "," + cz + " biome=" + w.getBiome(cx, y0, cz));
        flatten(-64, 63, -64, 63, 48);
        tradingHall();
        ironFarm();
        animalPens();
        mobFarm();
        storage();
        lamps();
        crops();
        furnaces();
        decor();
        buildBases();
        saveLayout();
    }

    void flatten(int x0, int x1, int z0, int z1, int clear) {
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                for (int y = -8; y <= -2; y++) set(x, y, z, Material.STONE);
                boolean path = Math.floorMod(x, 16) == 0 || Math.floorMod(z, 16) == 0;
                set(x, -1, z, path ? Material.STONE_BRICKS : Material.GRASS_BLOCK);
                for (int y = 0; y <= clear; y++) {
                    Block bl = b(x, y, z);
                    if (!bl.getType().isAir()) bl.setType(Material.AIR, false);
                }
            }
        }
    }

    static final Material[] WORKSTATIONS = {
            Material.LECTERN, Material.COMPOSTER, Material.BARREL, Material.BLAST_FURNACE, Material.SMOKER,
            Material.CARTOGRAPHY_TABLE, Material.BREWING_STAND, Material.FLETCHING_TABLE, Material.GRINDSTONE,
            Material.LOOM, Material.SMITHING_TABLE, Material.STONECUTTER, Material.CAULDRON};
    static final Villager.Profession[] PROFESSIONS = {
            Villager.Profession.LIBRARIAN, Villager.Profession.FARMER, Villager.Profession.FISHERMAN,
            Villager.Profession.ARMORER, Villager.Profession.BUTCHER, Villager.Profession.CARTOGRAPHER,
            Villager.Profession.CLERIC, Villager.Profession.FLETCHER, Villager.Profession.WEAPONSMITH,
            Villager.Profession.SHEPHERD, Villager.Profession.TOOLSMITH, Villager.Profession.MASON,
            Villager.Profession.LEATHERWORKER};

    /** 40 villagers in 1x1 glass trading cells, each facing its workstation. */
    void tradingHall() {
        int k = 0;
        for (int row = 0; row < 2; row++) {
            int z = row == 0 ? -59 : -53;
            int ws = row == 0 ? -58 : -54;   // workstation toward the corridor at z=-56
            int back = row == 0 ? -60 : -52;
            for (int x = -60; x <= -22; x += 2) {
                for (int y = 0; y <= 2; y++) {
                    set(x - 1, y, z, Material.GLASS);
                    set(x + 1, y, z, Material.GLASS);
                    set(x, y, back, Material.GLASS);
                }
                set(x, 2, z, Material.GLASS);
                set(x, 0, ws, WORKSTATIONS[k % WORKSTATIONS.length]);
                set(x, 1, ws, Material.GLASS);
                int prof = k % PROFESSIONS.length;
                w.spawn(loc(x + 0.5, 0, z + 0.5), Villager.class, v -> {
                    v.setProfession(PROFESSIONS[prof]);
                    v.setVillagerLevel(2);
                    v.setVillagerExperience(10);
                });
                k++;
            }
        }
        afk.add(new int[]{cx - 40, y0, cz - 56});
        afk.add(new int[]{cx - 30, y0, cz - 56});
    }

    /** Classic iron-farm core: 12 villagers + beds in a glass room watched by a caged zombie. */
    void ironFarm() {
        for (int x = -5; x <= 5; x++) for (int z = -60; z <= -50; z++) {
            boolean edge = x == -5 || x == 5 || z == -60 || z == -50;
            for (int y = 0; y <= 2; y++) if (edge) set(x, y, z, Material.GLASS);
            set(x, 3, z, Material.GLASS);
        }
        int beds = 0;
        for (int x = -4; x <= 4 && beds < 12; x += 2) {
            for (int z : new int[]{-59, -52}) {
                if (beds >= 12) break;
                int head = z == -59 ? z + 1 : z - 1;
                String face = z == -59 ? "south" : "north";
                set(x, 0, z, "minecraft:white_bed[facing=" + face + ",part=foot]", false);
                set(x, 0, head, "minecraft:white_bed[facing=" + face + ",part=head]", false);
                beds++;
            }
        }
        for (int i = 0; i < 12; i++) {
            w.spawn(loc(-3.5 + (i % 6) * 1.4, 0, -56 + (i / 6) * 2.0), Villager.class);
        }
        // zombie cage, stone roof so it never burns
        for (int y = 0; y <= 2; y++) {
            set(-1, y, -63, Material.GLASS); set(1, y, -63, Material.GLASS);
            set(0, y, -64, Material.GLASS); set(0, y, -62, Material.GLASS);
        }
        set(0, 2, -63, Material.STONE);
        w.spawn(loc(0.5, 0, -62.5), Zombie.class, zo -> {
            zo.setPersistent(true);
            zo.setRemoveWhenFarAway(false);
            zo.setShouldBurnInDay(false);
            zo.setAdult();
        });
        for (int i = 0; i < 3; i++) afk.add(new int[]{cx - 2 + i * 2, y0, cz - 46});
    }

    void animalPens() {
        Class<?>[] kinds = {Cow.class, Sheep.class, Chicken.class, Pig.class};
        for (int k = 0; k < 4; k++) {
            int ox = 14 + (k % 2) * 25, oz = -62 + (k / 2) * 25;
            for (int x = 0; x <= 21; x++) for (int z = 0; z <= 21; z++) {
                boolean edge = x == 0 || x == 21 || z == 0 || z == 21;
                if (edge) { set(ox + x, 0, oz + z, Material.GLASS); set(ox + x, 1, oz + z, Material.GLASS); }
            }
            @SuppressWarnings("unchecked")
            Class<? extends org.bukkit.entity.Entity> c = (Class<? extends org.bukkit.entity.Entity>) kinds[k];
            for (int i = 0; i < 50; i++) {
                w.spawn(loc(ox + 2 + rnd.nextInt(18) + 0.5, 0, oz + 2 + rnd.nextInt(18) + 0.5), c);
            }
        }
        for (int i = 0; i < 3; i++) afk.add(new int[]{cx + 37, y0, cz - 38 + i * 3});
    }

    /** Dark spawning room 44 blocks up with a trapdoor-edged drop shaft into hoppers/chests. */
    void mobFarm() {
        int fy = 44, x0 = -62, z0 = 0, size = 25;
        int hx0 = x0 + 10, hz0 = z0 + 10; // 4x4 hole hx0..hx0+3
        for (int x = 0; x < size; x++) for (int z = 0; z < size; z++) {
            int ax = x0 + x, az = z0 + z;
            boolean edge = x == 0 || x == size - 1 || z == 0 || z == size - 1;
            boolean hole = ax >= hx0 && ax <= hx0 + 3 && az >= hz0 && az <= hz0 + 3;
            set(ax, fy, az, hole ? Material.AIR : Material.STONE);
            set(ax, fy + 4, az, Material.STONE);
            for (int y = 1; y <= 3; y++) set(ax, fy + y, az, edge ? Material.STONE : Material.AIR);
        }
        // open trapdoors on the hole's ring so mobs path onto them and fall
        for (int ax = hx0; ax <= hx0 + 3; ax++) for (int az = hz0; az <= hz0 + 3; az++) {
            String face = null;
            if (az == hz0) face = "south";
            else if (az == hz0 + 3) face = "north";
            else if (ax == hx0) face = "east";
            else if (ax == hx0 + 3) face = "west";
            if (face != null) set(ax, fy, az, "minecraft:oak_trapdoor[facing=" + face + ",open=true,half=bottom]", false);
        }
        // shaft walls down to y0+20, hoppers + chests at the bottom
        for (int y = 20; y < fy; y++) {
            for (int ax = hx0 - 1; ax <= hx0 + 4; ax++) for (int az = hz0 - 1; az <= hz0 + 4; az++) {
                boolean wall = ax == hx0 - 1 || ax == hx0 + 4 || az == hz0 - 1 || az == hz0 + 4;
                set(ax, y, az, wall ? Material.STONE : Material.AIR);
            }
        }
        for (int ax = hx0; ax <= hx0 + 3; ax++) for (int az = hz0; az <= hz0 + 3; az++) {
            set(ax, 19, az, "minecraft:hopper[facing=down]", false);
            set(ax, 18, az, Material.CHEST);
        }
        for (int i = 0; i < 4; i++) afk.add(new int[]{cx + hx0 + (i % 2) * 3, y0, cz + hz0 + (i / 2) * 3});
    }

    /** 8 hopper rings with circulating items (+comparator->lamp taps) and an idle storage wall. */
    void storage() {
        Material[] items = {Material.COBBLESTONE, Material.IRON_INGOT, Material.REDSTONE, Material.OAK_LOG,
                Material.WHEAT, Material.BONE, Material.STRING, Material.ROTTEN_FLESH};
        for (int r = 0; r < 8; r++) {
            int ox = 2 + (r % 4) * 10, oz = 2 + (r / 4) * 10;
            List<int[]> ring = new ArrayList<>();
            for (int i = 0; i < 6; i++) ring.add(new int[]{ox + i, oz, 'E'});
            for (int i = 0; i < 6; i++) ring.add(new int[]{ox + 6, oz + i, 'S'});
            for (int i = 0; i < 6; i++) ring.add(new int[]{ox + 6 - i, oz + 6, 'W'});
            for (int i = 0; i < 6; i++) ring.add(new int[]{ox, oz + 6 - i, 'N'});
            for (int[] h : ring) {
                String face = switch (h[2]) { case 'E' -> "east"; case 'S' -> "south"; case 'W' -> "west"; default -> "north"; };
                set(h[0], 1, h[1], Material.STONE_BRICKS);
                set(h[0], 2, h[1], "minecraft:hopper[facing=" + face + "]", false);
            }
            for (int i = 0; i < 24; i += 4) {
                int[] h = ring.get(i);
                BlockState st = b(h[0], 2, h[1]).getState(false);
                if (st instanceof Container c) {
                    c.getInventory().addItem(new ItemStack(items[r], 64), new ItemStack(items[(r + 1) % 8], 32));
                }
            }
            // comparator tap from the first hopper of the north side into a lamp outside the ring
            int[] tap = ring.get(1);
            set(tap[0], 1, tap[1] - 1, Material.STONE_BRICKS);
            set(tap[0], 2, tap[1] - 1, "minecraft:comparator[facing=south]", true);
            setP(tap[0], 2, tap[1] - 2, Material.REDSTONE_LAMP);
        }
        // idle storage wall: chests with hoppers above, plus an idle input line
        for (int x = 0; x < 40; x++) {
            for (int row = 0; row < 2; row++) {
                int z = 24 + row;
                set(x, 0, z, Material.CHEST);
                set(x, 1, z, "minecraft:hopper[facing=down]", false);
            }
            set(x, 2, 24, "minecraft:hopper[facing=" + (x == 39 ? "down" : "east") + "]", false);
        }
        afk.add(new int[]{cx + 20, y0, cz + 22});
    }

    /** 1 Hz repeater-loop clock feeding an 8x16 lamp display through dust rows. */
    void lamps() {
        int x0 = 44, z0 = 26;
        for (int r = 0; r < 8; r++) {
            int z = z0 + r * 2;
            for (int x = 1; x <= 16; x++) {
                setP(x0 + x, 0, z, Material.REDSTONE_WIRE);
                setP(x0 + x, 0, z + 1, Material.REDSTONE_LAMP);
            }
            setP(x0, 0, z, Material.REDSTONE_WIRE);
            if (r < 7) setP(x0, 0, z + 1, Material.REDSTONE_WIRE);
        }
        // clock: a ring of 4 repeaters (delay 4) + dust; seeded by a redstone block that is removed again
        int kx = x0 - 6, kz = z0;
        set(kx, 0, kz, "minecraft:repeater[facing=west,delay=4]", true);       // outputs east
        setP(kx + 1, 0, kz, Material.REDSTONE_WIRE);
        set(kx + 1, 0, kz + 1, "minecraft:repeater[facing=north,delay=4]", true); // outputs south
        setP(kx + 1, 0, kz + 2, Material.REDSTONE_WIRE);
        set(kx, 0, kz + 2, "minecraft:repeater[facing=east,delay=4]", true);    // outputs west
        setP(kx - 1, 0, kz + 2, Material.REDSTONE_WIRE);
        set(kx - 1, 0, kz + 1, "minecraft:repeater[facing=south,delay=4]", true); // outputs north
        setP(kx - 1, 0, kz, Material.REDSTONE_WIRE);
        // tap: dust from the clock's east wire toward the display trunk
        for (int x = kx + 2; x < x0; x++) setP(x, 0, kz, Material.REDSTONE_WIRE);
        // seed a pulse
        setP(kx - 1, 1, kz, Material.REDSTONE_BLOCK);
        Bukkit.getScheduler().runTaskLater(plugin, () -> b(kx - 1, 1, kz).setType(Material.AIR, true), 3L);
    }

    void crops() {
        Material[] kinds = {Material.WHEAT, Material.CARROTS, Material.POTATOES, Material.BEETROOTS};
        int x0 = -40, x1 = 20, z0 = 36, z1 = 62;
        for (int x = x0 - 1; x <= x1 + 1; x++) for (int z = z0 - 1; z <= z1 + 1; z++) {
            boolean edge = x == x0 - 1 || x == x1 + 1 || z == z0 - 1 || z == z1 + 1;
            if (edge) { set(x, 0, z, Material.GLASS); set(x, 1, z, Material.GLASS); continue; }
            boolean water = Math.floorMod(x - x0, 9) == 4;
            if (water) { set(x, -1, z, Material.WATER); continue; }
            set(x, -1, z, "minecraft:farmland[moisture=7]", false);
            Material crop = kinds[Math.floorMod((x - x0) / 9, kinds.length)];
            BlockData d = Bukkit.createBlockData(crop);
            if (d instanceof Ageable ag) ag.setAge(rnd.nextInt(ag.getMaximumAge()));
            b(x, 0, z).setBlockData(d, false);
        }
        for (int i = 0; i < 8; i++) {
            set(x0 + 4 + i * 7, 0, z0 - 2, Material.COMPOSTER);
            w.spawn(loc(x0 + 2.5 + i * 7, 0, z0 + 2.5), Villager.class, v -> {
                v.setProfession(Villager.Profession.FARMER);
                v.setVillagerLevel(2);
            });
        }
        afk.add(new int[]{cx - 10, y0, cz + 33});
        afk.add(new int[]{cx + 5, y0, cz + 33});
    }

    void furnaces() {
        for (int i = 0; i < 24; i++) {
            int x = 44 + (i % 12) * 1, z = 4 + (i / 12) * 6;
            set(x, 0, z, Material.CHEST);
            set(x, 1, z, "minecraft:hopper[facing=down]", false);
            set(x, 2, z, "minecraft:furnace[facing=south]", false);
            set(x, 3, z, "minecraft:hopper[facing=down]", false);
            set(x, 4, z, Material.CHEST);
            BlockState fs = b(x, 2, z).getState(false);
            if (fs instanceof Furnace f) {
                f.getInventory().setSmelting(new ItemStack(Material.COBBLESTONE, 64));
                f.getInventory().setFuel(new ItemStack(Material.COAL, 16));
            }
            BlockState cs = b(x, 4, z).getState(false);
            if (cs instanceof Container c) {
                c.getInventory().addItem(new ItemStack(Material.COBBLESTONE, 64), new ItemStack(Material.COBBLESTONE, 64),
                        new ItemStack(Material.RAW_IRON, 64));
            }
        }
    }

    void decor() {
        for (int x = -60; x <= -22; x += 2) {
            set(x, 0, -64, Material.STONE_BRICKS);
            set(x, 1, -64, Material.STONE_BRICKS);
            try {
                w.spawn(loc(x + 0.5, 1.5, -62.97), ItemFrame.class, f -> {
                    f.setFacingDirection(BlockFace.SOUTH, true);
                    f.setItem(new ItemStack(Material.DIAMOND_SWORD));
                });
            } catch (Exception ignored) {
            }
        }
        for (int i = 0; i < 20; i++) {
            w.spawn(loc(-62 + i * 6 + 0.5, 0, 0.5), ArmorStand.class);
        }
    }

    void buildBases() {
        for (int i = 0; i < 20; i++) {
            double ang = i * Math.PI * 2 / 20 + 0.3, rad = 450 + (i % 5) * 220;
            int bx = 0, bz = 0, by = 0;
            // players don't build bases on open ocean: rotate until the site is dry land
            for (int tries = 0; tries < 24; tries++, ang += 0.05) {
                bx = cx + (int) (Math.cos(ang) * rad);
                bz = cz + (int) (Math.sin(ang) * rad);
                for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) w.getChunkAt((bx >> 4) + dx, (bz >> 4) + dz);
                Block topB = w.getHighestBlockAt(bx, bz, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                by = topB.getY() + 1;
                if (!topB.isLiquid() && by > w.getSeaLevel()) break;
            }
            buildBase(bx, by, bz);
            bases.add(new int[]{bx, by, bz});
        }
    }

    void buildBase(int bx, int by, int bz) {
        int ocx = cx, oy = y0, ocz = cz;
        cx = bx; y0 = by; cz = bz;
        try {
            flatten(-10, 10, -10, 10, 20);
            for (int x = -9; x <= -2; x++) for (int z = -9; z <= -2; z++) {
                boolean edge = x == -9 || x == -2 || z == -9 || z == -2;
                if (edge) { set(x, 0, z, Material.GLASS); set(x, 1, z, Material.GLASS); }
            }
            for (int i = 0; i < 8; i++) w.spawn(loc(-6.5 + (i % 3), 0, -6.5 + (i / 3)), Cow.class);
            for (int i = 0; i < 6; i++) w.spawn(loc(-4.5, 0, -7.5 + i * 0.8), Sheep.class);
            for (int x = 2; x <= 8; x++) {
                for (int z = 2; z <= 8; z++) {
                    if (x == 5) { set(x, -1, z, Material.WATER); continue; }
                    set(x, -1, z, "minecraft:farmland[moisture=7]", false);
                    BlockData d = Bukkit.createBlockData(Material.WHEAT);
                    if (d instanceof Ageable ag) ag.setAge(rnd.nextInt(7));
                    b(x, 0, z).setBlockData(d, false);
                }
            }
            set(-8, 0, 4, Material.CHEST);
            for (int x = -7; x <= -2; x++) set(x, 0, 4, "minecraft:hopper[facing=east]", false);
            set(-1, 0, 4, Material.CHEST);
            for (int i = 0; i < 2; i++) {
                set(-8 + i * 2, 0, 8, "minecraft:furnace[facing=south]", false);
                BlockState fs = b(-8 + i * 2, 0, 8).getState(false);
                if (fs instanceof Furnace f) {
                    f.getInventory().setSmelting(new ItemStack(Material.RAW_IRON, 64));
                    f.getInventory().setFuel(new ItemStack(Material.COAL, 16));
                }
            }
            for (int x = 1; x <= 5; x++) for (int z = -9; z <= -5; z++) {
                boolean edge = x == 1 || x == 5 || z == -9 || z == -5;
                for (int y = 0; y <= 2; y++) if (edge) set(x, y, z, Material.OAK_PLANKS);
                set(x, 3, z, Material.OAK_PLANKS);
            }
            set(3, 0, -5, Material.AIR); set(3, 1, -5, Material.AIR);
            set(2, 0, -8, "minecraft:red_bed[facing=east,part=foot]", false);
            set(3, 0, -8, "minecraft:red_bed[facing=east,part=head]", false);
            set(2, 0, -6, "minecraft:red_bed[facing=east,part=foot]", false);
            set(3, 0, -6, "minecraft:red_bed[facing=east,part=head]", false);
            set(4, 0, -7, Material.COMPOSTER);
            for (int i = 0; i < 2; i++) w.spawn(loc(2.5 + i, 0, -7.5), Villager.class);
        } finally {
            cx = ocx; y0 = oy; cz = ocz;
        }
    }
}
