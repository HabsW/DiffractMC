package difflux.chaos;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.block.BlockRedstoneEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerStatisticIncrementEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Team;

/**
 * Test only. A normal plugin (not island-safe) that, from events that fire inside the tick, does random things all
 * over the world: moves, damages and removes far entities, sets and reads far blocks, spawns mobs, changes teams,
 * links mobs to far targets and leash holders. It also puts its own code inside vanilla mob goals (a target
 * predicate), mob look controls and a map renderer. On a server that keeps plugins single-threaded, every piece of its
 * code runs on one thread at a time: the counters ending in "MaxConcurrent" must be 1.
 */
public final class ChaosPlugin extends JavaPlugin implements Listener {
    static final Map<String, Concurrency> CONC = new TreeMap<>();
    private final Map<String, AtomicLong> actions = new TreeMap<>();
    private final Map<String, AtomicLong> failures = new TreeMap<>();
    private final Set<Object> touched = Collections.newSetFromMap(new WeakHashMap<>());
    /** Plain HashMap on purpose: only safe if plugin code runs on one thread at a time. */
    private final HashMap<Integer, Integer> plain = new HashMap<>();
    private SplittableRandom random = new SplittableRandom(1);
    private Team team;
    private final AtomicLong events = new AtomicLong();
    private int rate;

    /** How many threads run a piece of code at the same time (nested calls on one thread count once). */
    static final class Concurrency {
        final AtomicInteger now = new AtomicInteger();
        final AtomicInteger max = new AtomicInteger();
        final AtomicLong calls = new AtomicLong();
        final ThreadLocal<int[]> depth = ThreadLocal.withInitial(() -> new int[1]);

        void enter() {
            this.calls.incrementAndGet();
            if (this.depth.get()[0]++ == 0) {
                this.max.accumulateAndGet(this.now.incrementAndGet(), Math::max);
            }
        }

        void leave() {
            if (--this.depth.get()[0] == 0) {
                this.now.decrementAndGet();
            }
        }
    }

    static synchronized Concurrency conc(final String name) {
        return CONC.computeIfAbsent(name, k -> new Concurrency());
    }

    private final Concurrency listener = conc("listener");

    @Override
    public void onEnable() {
        this.rate = Integer.getInteger("chaos.rate", 40);
        this.random = new SplittableRandom(Long.getLong("chaos.seed", 1L));
        Bukkit.getPluginManager().registerEvents(this, this);
        this.team = Bukkit.getScoreboardManager().getMainScoreboard().getTeam("chaos");
        if (this.team == null) {
            this.team = Bukkit.getScoreboardManager().getMainScoreboard().registerNewTeam("chaos");
        }
        Bukkit.getScheduler().runTaskTimer(this, () -> this.act("task"), 40L, 1L);
        Bukkit.getScheduler().runTaskTimer(this, this::plantCode, 100L, 100L);
        Bukkit.getScheduler().runTaskLater(this, this::placeMap, 200L);
    }

    // ---------------------------------------------------------------- events (fired inside the tick)

    private void on(final String what, final int oneIn) {
        this.listener.enter();
        try {
            this.events.incrementAndGet();
            this.plain.merge(what.hashCode(), 1, Integer::sum); // breaks if two threads get here at once
            if (this.random.nextInt(oneIn) == 0) {
                this.act(what);
            }
        } finally {
            this.listener.leave();
        }
    }

    @EventHandler public void a(final CreatureSpawnEvent e) { this.on("spawn", 4); }
    @EventHandler public void b(final EntityDamageEvent e) { this.on("damage", 8); }
    @EventHandler public void c(final EntityDeathEvent e) { this.on("death", 4); }
    @EventHandler public void d(final EntityTargetEvent e) { this.on("target", 8); }
    @EventHandler public void f(final EntityChangeBlockEvent e) { this.on("changeBlock", 8); }
    @EventHandler public void g(final BlockPhysicsEvent e) { this.on("physics", this.rate * 50); }
    @EventHandler public void h(final BlockRedstoneEvent e) { this.on("redstone", this.rate * 5); }
    @EventHandler public void i(final ItemSpawnEvent e) { this.on("itemSpawn", 8); }
    @EventHandler public void j(final ProjectileHitEvent e) { this.on("projectile", 4); }
    @EventHandler public void k(final BlockFromToEvent e) { this.on("fluid", this.rate * 5); }
    @EventHandler public void l(final PlayerStatisticIncrementEvent e) { this.on("stat", this.rate * 5); }

    // ---------------------------------------------------------------- random actions

    private void act(final String from) {
        final int kind = this.random.nextInt(12);
        final String name = switch (kind) {
            case 0 -> "teleportFar";
            case 1 -> "setFarBlock";
            case 2 -> "readFarBlocks";
            case 3 -> "spawnFar";
            case 4 -> "removeFar";
            case 5 -> "damageFar";
            case 6 -> "team";
            case 7 -> "scanEntities";
            case 8 -> "targetFar";
            case 9 -> "leashFar";
            case 10 -> "explodeFar";
            default -> "velocityFar";
        };
        this.actions.computeIfAbsent(name, k -> new AtomicLong()).incrementAndGet();
        try {
            this.doAct(kind);
        } catch (final Throwable t) {
            this.failures.computeIfAbsent(name + ":" + t.getClass().getSimpleName(), k -> new AtomicLong()).incrementAndGet();
        }
    }

    private <T> T pick(final List<T> list) {
        return list.isEmpty() ? null : list.get(this.random.nextInt(list.size()));
    }

    private Player randomPlayer() {
        return this.pick(new ArrayList<>(Bukkit.getOnlinePlayers()));
    }

    private LivingEntity randomMob(final World w) {
        final List<LivingEntity> l = new ArrayList<>();
        for (final LivingEntity e : w.getLivingEntities()) {
            if (!(e instanceof Player)) {
                l.add(e);
            }
        }
        return this.pick(l);
    }

    private Location near(final Player p, final int r) {
        return p.getLocation().add(this.random.nextInt(-r, r + 1), 0, this.random.nextInt(-r, r + 1));
    }

    private void doAct(final int kind) {
        final Player p = this.randomPlayer();
        if (p == null) {
            return;
        }
        final World w = p.getWorld();
        switch (kind) {
            case 0 -> {
                final LivingEntity m = this.randomMob(w);
                if (m != null) {
                    m.teleport(this.near(p, 8));
                }
            }
            case 1 -> {
                final Location l = this.near(p, 24);
                l.setY(w.getHighestBlockYAt(l) + 1);
                w.getBlockAt(l).setType(this.random.nextBoolean() ? Material.COBBLESTONE : Material.AIR);
            }
            case 2 -> {
                int n = 0;
                for (int i = 0; i < 64; ++i) {
                    final Location l = this.near(p, 48);
                    n += w.getBlockAt(l).getType().ordinal() & 1;
                    n += w.getHighestBlockYAt(l) & 1;
                }
                this.plain.merge(-1, n, Integer::sum);
            }
            case 3 -> {
                final Location l = this.near(p, 16);
                l.setY(w.getHighestBlockYAt(l) + 1);
                w.spawn(l, Zombie.class);
            }
            case 4 -> {
                final LivingEntity m = this.randomMob(w);
                if (m != null && !(m instanceof org.bukkit.entity.Villager)) {
                    m.remove();
                }
            }
            case 5 -> {
                final LivingEntity m = this.randomMob(w);
                if (m != null) {
                    m.damage(1.0);
                }
            }
            case 6 -> {
                final LivingEntity m = this.randomMob(w);
                if (m != null) {
                    if (this.team.hasEntity(m)) {
                        this.team.removeEntity(m);
                    } else {
                        this.team.addEntity(m);
                    }
                }
            }
            case 7 -> {
                int n = w.getEntities().size();
                n += p.getNearbyEntities(32, 32, 32).size();
                this.plain.merge(-2, n, Integer::sum);
            }
            case 8 -> {
                final LivingEntity a = this.randomMob(w), b = this.randomMob(w);
                if (a instanceof Mob mob && b != null && a != b) {
                    mob.setTarget(b);
                }
            }
            case 9 -> {
                final LivingEntity a = this.randomMob(w), b = this.randomMob(w);
                if (a != null && b != null && a != b && a instanceof org.bukkit.entity.Animals) {
                    a.setLeashHolder(b);
                }
            }
            case 10 -> {
                final LivingEntity m = this.randomMob(w);
                if (m != null && !(m instanceof org.bukkit.entity.Villager)) {
                    w.createExplosion(m.getLocation(), 1.0F, false, false);
                }
            }
            default -> {
                final LivingEntity m = this.randomMob(w);
                if (m != null) {
                    m.setVelocity(new org.bukkit.util.Vector(this.random.nextDouble(-1, 1), 0.4, this.random.nextDouble(-1, 1)));
                }
            }
        }
    }

    // ---------------------------------------------------------------- plugin code inside vanilla objects

    private static final Concurrency PREDICATE = conc("goalPredicateMaxConcurrent");
    private static final Concurrency LOOK = conc("lookControlMaxConcurrent");
    private static final Concurrency RENDER = conc("mapRendererMaxConcurrent");

    private static java.lang.reflect.Field field(final String name) throws ReflectiveOperationException {
        final java.lang.reflect.Field f = net.minecraft.world.entity.Mob.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    /** A vanilla goal with a target predicate from this plugin, and a look control from this plugin, on some mobs. */
    private void plantCode() {
        try {
            final java.lang.reflect.Field targets = field("targetSelector"), look = field("lookControl");
            int added = 0;
            for (final World w : Bukkit.getWorlds()) {
                for (final Mob m : w.getEntitiesByClass(Mob.class)) {
                    final net.minecraft.world.entity.Mob h = ((org.bukkit.craftbukkit.entity.CraftMob) m).getHandle();
                    if (added >= 200 || !this.touched.add(h)) {
                        continue;
                    }
                    added++;
                    if ((h.getId() & 1) == 0) {
                        final net.minecraft.world.entity.ai.goal.GoalSelector g = (net.minecraft.world.entity.ai.goal.GoalSelector) targets.get(h);
                        g.addGoal(9, new net.minecraft.world.entity.ai.goal.target.NearestAttackableTargetGoal<>(h,
                                net.minecraft.world.entity.animal.chicken.Chicken.class, false, (target, level) -> {
                                    PREDICATE.enter();
                                    try {
                                        return false;
                                    } finally {
                                        PREDICATE.leave();
                                    }
                                }));
                    } else {
                        look.set(h, new ChaosLook(h));
                    }
                }
            }
        } catch (final Throwable t) {
            this.failures.computeIfAbsent("plantCode:" + t, k -> new AtomicLong()).incrementAndGet();
        }
    }

    static final class ChaosLook extends net.minecraft.world.entity.ai.control.LookControl {
        ChaosLook(final net.minecraft.world.entity.Mob mob) {
            super(mob);
        }

        @Override
        public void tick() {
            LOOK.enter();
            try {
                super.tick();
            } finally {
                LOOK.leave();
            }
        }
    }

    /** Item frames with a map this plugin draws, next to a few players. */
    private void placeMap() {
        try {
            int placed = 0;
            for (final Player p : Bukkit.getOnlinePlayers()) {
                if (placed++ >= 8) {
                    break;
                }
                final World w = p.getWorld();
                final MapView view = Bukkit.createMap(w);
                view.addRenderer(new MapRenderer() {
                    @Override
                    public void render(final MapView map, final MapCanvas canvas, final Player player) {
                        RENDER.enter();
                        try {
                            canvas.setPixelColor(placed(map), 1, java.awt.Color.RED);
                        } finally {
                            RENDER.leave();
                        }
                    }
                });
                final ItemStack item = new ItemStack(Material.FILLED_MAP);
                final MapMeta meta = (MapMeta) item.getItemMeta();
                meta.setMapView(view);
                item.setItemMeta(meta);
                final Location l = p.getLocation().add(1, 1, 0);
                final ItemFrame frame = w.spawn(l, ItemFrame.class, f -> f.setFixed(true));
                frame.setItem(item);
            }
        } catch (final Throwable t) {
            this.failures.computeIfAbsent("placeMap:" + t, k -> new AtomicLong()).incrementAndGet();
        }
    }

    private static int placed(final MapView map) {
        return map.getId() & 63;
    }

    @Override
    public void onDisable() {
        final String out = System.getProperty("chaos.out");
        if (out == null) {
            return;
        }
        final StringBuilder sb = new StringBuilder();
        sb.append("events\t").append(this.events.get()).append('\n');
        for (final Map.Entry<String, Concurrency> e : CONC.entrySet()) {
            sb.append(e.getKey()).append("Calls\t").append(e.getValue().calls.get()).append('\n');
            sb.append(e.getKey().endsWith("MaxConcurrent") ? e.getKey() : e.getKey() + "MaxConcurrent").append('\t').append(e.getValue().max.get()).append('\n');
        }
        this.actions.forEach((k, v) -> sb.append("action.").append(k).append('\t').append(v.get()).append('\n'));
        this.failures.forEach((k, v) -> sb.append("failure.").append(k.replace('\t', ' ').replace('\n', ' ')).append('\t').append(v.get()).append('\n'));
        try {
            Files.writeString(Path.of(out), sb.toString());
        } catch (final Exception ex) {
            this.getLogger().warning("chaos: " + ex);
        }
    }
}
