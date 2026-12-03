package difflux;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Which plugins may run their event listeners directly on island threads.
 *
 * <p>A plugin opts in with {@code difflux-island-safe: true} in its plugin.yml / paper-plugin.yml. The server owner
 * can override with {@code -Ddifflux.islandSafePlugins=A,B} and {@code -Ddifflux.islandUnsafePlugins=C}. Every other
 * plugin's listeners run with all islands stopped, exactly like Paper's single thread.
 *
 * <p>{@code folia-supported: true} is not enough on its own: Difflux has no Folia classes, so such a plugin detects
 * Paper and may use code written for one thread. {@code -Ddifflux.trustFoliaPlugins=true} trusts the flag anyway.
 */
public final class PluginSafety {
    private PluginSafety() {
    }

    private static final Set<String> FORCE_SAFE = names("difflux.islandSafePlugins");
    private static final Set<String> FORCE_UNSAFE = names("difflux.islandUnsafePlugins");
    private static final boolean TRUST_FOLIA = Boolean.getBoolean("difflux.trustFoliaPlugins");

    private static Set<String> names(final String prop) {
        final String v = System.getProperty(prop, "");
        final Set<String> s = new HashSet<>();
        for (final String n : v.split(",")) {
            if (!n.isBlank()) {
                s.add(n.trim().toLowerCase(java.util.Locale.ROOT));
            }
        }
        return s;
    }

    /** Verdict per plugin main class: computed once, outside any lock, and dropped with the class on a plugin reload. */
    private static final ClassValue<Boolean> SAFE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            try {
                return compute(JavaPlugin.getProvidingPlugin(type));
            } catch (final Throwable t) {
                return false;
            }
        }
    };

    public static boolean islandSafe(final Plugin plugin) {
        if (plugin instanceof JavaPlugin) {
            return SAFE.get(plugin.getClass());
        }
        return FORCE_SAFE.contains(plugin.getName().toLowerCase(java.util.Locale.ROOT))
                && !FORCE_UNSAFE.contains(plugin.getName().toLowerCase(java.util.Locale.ROOT));
    }

    private static boolean compute(final Plugin plugin) {
        final String name = plugin.getName().toLowerCase(java.util.Locale.ROOT);
        if (FORCE_UNSAFE.contains(name)) {
            return false;
        }
        if (FORCE_SAFE.contains(name)) {
            return true;
        }
        if (!(plugin instanceof JavaPlugin jp)) {
            return false;
        }
        // either descriptor may carry the flag (a plugin can ship both)
        for (final String file : Arrays.asList("paper-plugin.yml", "plugin.yml")) {
            try (InputStream in = jp.getResource(file)) {
                if (in == null) {
                    continue;
                }
                final Object root = new org.yaml.snakeyaml.Yaml().load(new InputStreamReader(in, StandardCharsets.UTF_8));
                if (root instanceof Map<?, ?> map
                        && (isTrue(map.get("difflux-island-safe")) || (TRUST_FOLIA && isTrue(map.get("folia-supported"))))) {
                    return true;
                }
            } catch (final Exception ignored) {
                // unreadable descriptor: not island-safe
            }
        }
        return false;
    }

    private static boolean isTrue(final Object value) {
        return Boolean.TRUE.equals(value) || (value instanceof String str && str.trim().equalsIgnoreCase("true"));
    }

    private static final ClassValue<Plugin> OWNER = new ClassValue<>() {
        @Override
        protected Plugin computeValue(final Class<?> type) {
            try {
                return JavaPlugin.getProvidingPlugin(type);
            } catch (final Throwable t) {
                return null;
            }
        }
    };

    /**
     * Plugin code that island code calls outside of events (custom mob goals from Paper's MobGoals API): true when
     * it must run with the world stopped, which is always unless its plugin is island-safe.
     */
    public static boolean mustStopFor(final Object pluginObject) {
        if (!Islands.mustStop() || Islands.holdsPluginLock()) {
            return false;
        }
        if (Islands.mustStopChecker()) {
            return true;
        }
        final Plugin p = OWNER.get(pluginObject.getClass());
        return p == null || !islandSafe(p);
    }

    // ---------------------------------------------------------------- plugin code outside events

    private static final ClassLoader SERVER_LOADER = PluginSafety.class.getClassLoader();
    private static final int SERVER = 0, SAFE_PLUGIN = 1, PLUGIN = 2;

    /**
     * Who wrote a class: the server (its own loader, the JDK), an island-safe plugin, or other plugin code. Classes from
     * any other loader (a plugin's libraries, a loader a plugin made) count as plugin code that isn't island-safe.
     */
    private static final ClassValue<Integer> KIND = new ClassValue<>() {
        @Override
        protected Integer computeValue(final Class<?> type) {
            final ClassLoader l = type.getClassLoader();
            if (l == null || l == SERVER_LOADER || l == ClassLoader.getPlatformClassLoader() || l == ClassLoader.getSystemClassLoader()) {
                return SERVER;
            }
            try {
                return islandSafe(JavaPlugin.getProvidingPlugin(type)) ? SAFE_PLUGIN : PLUGIN;
            } catch (final Throwable t) {
                return PLUGIN;
            }
        }
    };

    /** True for plugin code that is not island-safe (see {@link #KIND}). */
    public static boolean isUnsafePluginClass(final Class<?> type) {
        return KIND.get(type) == PLUGIN;
    }

    /**
     * Plugin code that island code reaches through Minecraft's own classes (a custom entity class, a goal or brain
     * behaviour added through NMS): true when it must run with the world stopped.
     */
    public static boolean mustStopForClass(final Class<?> type) {
        final int k = KIND.get(type);
        return k != SERVER && Islands.mustStop() && (k == PLUGIN || Islands.mustStopChecker());
    }

    /**
     * An entity about to tick on an island: true when it must tick with the world stopped. Its class comes from a
     * plugin, a pause moved it far during this phase, a plugin replaced its movement, look or jump control or its
     * navigation, or its target, owner or leash holder lies past the island's limit (see {@link Reach#linksFar}).
     */
    public static boolean mustStopForEntity(final net.minecraft.world.entity.Entity e) {
        if (mustStopForClass(e.getClass())) {
            return true;
        }
        if (!Islands.mustStop()) {
            return false;
        }
        return (e.level() instanceof net.minecraft.server.level.ServerLevel l && e.diffluxDisplaced == l.diffluxStamp)
                || (e instanceof net.minecraft.world.entity.Mob m && m.diffluxPluginControls()) || Reach.linksFar(e);
    }

    /** A mob's controls or navigation: true if one of them is plugin code that isn't island-safe. */
    public static boolean pluginControls(final Object move, final Object look, final Object jump, final Object navigation) {
        return isUnsafePluginObject(move) || isUnsafePluginObject(look) || isUnsafePluginObject(jump) || isUnsafePluginObject(navigation);
    }

    // ---------------------------------------------------------------- plugin code inside vanilla objects

    /**
     * A goal, behaviour, sensor or control: true if it is plugin code that isn't island-safe, or a vanilla one that
     * holds such code (a target predicate from a plugin, for example). Fields are scanned once, when it is added.
     */
    public static boolean isUnsafePluginObject(final Object o) {
        return o != null && (KIND.get(o.getClass()) == PLUGIN || holdsPluginCode(o, 0));
    }

    private static final java.lang.reflect.Field[] NO_FIELDS = new java.lang.reflect.Field[0];

    /** Instance fields that can hold objects (scanned for plugin code). */
    private static final ClassValue<java.lang.reflect.Field[]> FIELDS = new ClassValue<>() {
        @Override
        protected java.lang.reflect.Field[] computeValue(final Class<?> type) {
            final java.util.ArrayList<java.lang.reflect.Field> out = new java.util.ArrayList<>();
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                for (final java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        out.add(f);
                    } catch (final RuntimeException ignored) {
                        // not readable: skipped
                    }
                }
            }
            return out.isEmpty() ? NO_FIELDS : out.toArray(NO_FIELDS);
        }
    };

    /** Mob AI parts (goals, behaviours, targeting conditions and their lambdas): scanned a few levels deep. */
    private static final ClassValue<Boolean> SCAN_INTO = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            return type.getName().startsWith("net.minecraft.world.entity.ai.")
                    && !net.minecraft.world.entity.Entity.class.isAssignableFrom(type);
        }
    };

    private static boolean holdsPluginCode(final Object o, final int depth) {
        if (KIND.get(o.getClass()) != SERVER) {
            return false; // island-safe plugin code (unsafe code is caught by the caller)
        }
        for (final java.lang.reflect.Field f : FIELDS.get(o.getClass())) {
            final Object v;
            try {
                v = f.get(o);
            } catch (final Throwable t) {
                continue;
            }
            if (v == null) {
                continue;
            }
            final Class<?> c = v.getClass();
            if (KIND.get(c) == PLUGIN) {
                return true;
            }
            if (depth < 3 && SCAN_INTO.get(c) && holdsPluginCode(v, depth + 1)) {
                return true;
            }
            if (depth < 3 && holdsPluginElements(v, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    /** The first elements of a collection, map or array a goal holds (a list of plugin predicates, for example). */
    private static boolean holdsPluginElements(final Object v, final int depth) {
        final Iterable<?> elements;
        if (v instanceof java.util.Collection<?> c) {
            elements = c;
        } else if (v instanceof Map<?, ?> m) {
            elements = m.values();
        } else if (v instanceof Object[] a) {
            elements = Arrays.asList(a);
        } else {
            return false;
        }
        try {
            int n = 0;
            for (final Object e : elements) {
                if (++n > 32) {
                    break;
                }
                if (e != null && (KIND.get(e.getClass()) == PLUGIN || (SCAN_INTO.get(e.getClass()) && holdsPluginCode(e, depth)))) {
                    return true;
                }
            }
        } catch (final RuntimeException ignored) {
            // changed while scanning: treated as no plugin code
        }
        return false;
    }

    /**
     * An item frame showing a map that a plugin draws (a MapRenderer that isn't island-safe): its tracker update runs
     * on the tick thread, not on a helper, because sending the map calls the renderer.
     */
    public static boolean pluginMap(final net.minecraft.world.entity.decoration.ItemFrame frame) {
        final net.minecraft.world.level.saveddata.maps.MapId id = frame.cachedMapId;
        if (id == null) {
            return false;
        }
        final net.minecraft.world.level.saveddata.maps.MapItemSavedData data = net.minecraft.world.item.MapItem.getSavedData(id, frame.level());
        if (data == null) {
            return false;
        }
        for (final org.bukkit.map.MapRenderer r : data.mapView.getRenderers()) {
            if (KIND.get(r.getClass()) == PLUGIN) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- shared plugin lock (-Ddifflux.pluginLock)

    /**
     * On by default ({@code -Ddifflux.pluginLock=false} turns it off): listeners of plugins that aren't island-safe run on the island thread under one
     * shared lock instead of pausing the world. Plugin code then runs one call at a time (as on Paper) while the other
     * islands keep ticking; when it reaches past its island (a block, block entity or entity there, a world-wide entity
     * list, anything Paper checks the thread for), the world pauses on the spot and stays paused until the end of that
     * unit of work.
     */
    public static final boolean PLUGIN_LOCK = !"false".equalsIgnoreCase(System.getProperty("difflux.pluginLock"));

    private static final class SharedLock extends java.util.concurrent.locks.ReentrantLock {
        Thread holder() {
            return this.getOwner();
        }
    }

    private static final SharedLock PLUGIN_CODE = new SharedLock();
    private static final java.util.concurrent.atomic.LongAdder PLUGIN_RUNS = new java.util.concurrent.atomic.LongAdder(),
            PLUGIN_WAITS = new java.util.concurrent.atomic.LongAdder(), PLUGIN_HANDOFFS = new java.util.concurrent.atomic.LongAdder(),
            LOCK_WAIT_NANOS = new java.util.concurrent.atomic.LongAdder(), LOCK_HELD_NANOS = new java.util.concurrent.atomic.LongAdder();

    /** Runs plugin code on this island thread under the shared plugin lock (see {@link #PLUGIN_LOCK}). */
    public static void runPluginCode(final Runnable code) {
        boolean acquired = false;
        if (!PLUGIN_CODE.isHeldByCurrentThread()) {
            acquired = PLUGIN_CODE.tryLock();
            if (!acquired) {
                PLUGIN_WAITS.increment();
                final long start = System.nanoTime();
                boolean suspect = false;
                while (!(acquired = PLUGIN_CODE.tryLock())) {
                    Islands.pausePoint(); // a pause (another island's plugin code reaching out) parks this thread
                    java.util.concurrent.locks.LockSupport.parkNanos(20_000L);
                    // the holder waits for a lock this thread holds: it can't go on, so this thread's plugin code runs now
                    if (System.nanoTime() - start > 10_000_000L && Islands.waitsFor(PLUGIN_CODE.holder(), Thread.currentThread())) {
                        if (suspect) {
                            PLUGIN_HANDOFFS.increment();
                            reportPluginHandoff();
                            break;
                        }
                        suspect = true;
                    } else {
                        suspect = false;
                    }
                }
                LOCK_WAIT_NANOS.add(System.nanoTime() - start);
            }
        }
        PLUGIN_RUNS.increment();
        Islands.pluginCode(1);
        Islands.lockedCode(1);
        final long held = acquired ? System.nanoTime() : 0L;
        try {
            code.run();
        } finally {
            Islands.lockedCode(-1);
            Islands.pluginCode(-1);
            if (!Islands.inPluginCode()) {
                Islands.endPluginPause();
            }
            if (acquired) {
                LOCK_HELD_NANOS.add(System.nanoTime() - held);
                PLUGIN_CODE.unlock();
            }
        }
    }

    // ---------------------------------------------------------------- slow plugin calls

    /** A listener call during the island phase longer than this (default 100 ms) is logged with its plugin. */
    static final long SLOW_CALL_NANOS = Long.getLong("difflux.slowPluginCallMillis", 100L) * 1_000_000L;
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder> SLOW_CALLS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> SLOW_CALL_LOGGED = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * After a plugin's listener ran during the island phase: a slow call (a database or web request on the server
     * thread) holds up every pause and every other plugin call meanwhile, so it is counted and logged with the plugin
     * (at most once per plugin every 5 minutes).
     */
    public static void timed(final org.bukkit.plugin.Plugin plugin, final org.bukkit.event.Event event, final long t0) {
        final long took = System.nanoTime() - t0;
        if (took < SLOW_CALL_NANOS) {
            return;
        }
        final String name = plugin.getName();
        SLOW_CALLS.computeIfAbsent(name, k -> new java.util.concurrent.atomic.LongAdder()).increment();
        final long now = System.nanoTime();
        final Long last = SLOW_CALL_LOGGED.get(name);
        if (last == null || now - last > 300_000_000_000L) {
            SLOW_CALL_LOGGED.put(name, now); // two threads logging the same plugin at once is harmless
            org.slf4j.LoggerFactory.getLogger("Difflux").warn("{} took {} ms for one {} while islands were ticking. Pauses and other "
                    + "plugin calls wait for it; slow work (database, web requests) belongs in an async task. /difflux counts these.",
                    name, took / 1_000_000L, event.getEventName());
        }
    }

    private static final java.util.Set<String> PLUGIN_HANDOFF_SITES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void reportPluginHandoff() {
        final String site = StackWalker.getInstance().walk(st -> st.filter(f -> !f.getClassName().startsWith("difflux.")
                && !f.getClassName().startsWith("io.papermc.paper.plugin.manager") && !f.getClassName().startsWith("org.bukkit.plugin"))
                .limit(2).map(f -> f.getClassName().substring(f.getClassName().lastIndexOf('.') + 1) + "." + f.getMethodName() + ":" + f.getLineNumber())
                .reduce((a, b) -> a + " < " + b).orElse("?"));
        if (PLUGIN_HANDOFF_SITES.size() < 8 && PLUGIN_HANDOFF_SITES.add(site)) {
            org.slf4j.LoggerFactory.getLogger("Difflux").warn("plugin code ran while the plugin lock's holder waited for a lock "
                    + "this thread holds (code that fires an event while holding a lock); the two plugin calls interleave, from {}", site);
        }
    }

    /**
     * Island-safe plugin code (listeners of island-safe plugins, also inside a checkerboard area): runs inline, without
     * the shared lock, but with the same ownership checks, so a reach past the thread's limit pauses the world first.
     */
    public static void runChecked(final Runnable code) {
        Islands.pluginCode(1);
        try {
            code.run();
        } finally {
            Islands.pluginCode(-1);
            if (!Islands.inPluginCode()) {
                Islands.endPluginPause();
            }
        }
    }

    /**
     * Plugin code reached from island code (a plugin's goal, brain behaviour, entity or statistic listener): under the
     * shared plugin lock with -Ddifflux.pluginLock, otherwise with the world paused.
     */
    public static <T> T isolate(final java.util.function.Supplier<T> op) {
        if (!Islands.mustStop() || Islands.holdsPluginLock()) {
            return op.get();
        }
        if (PLUGIN_LOCK) {
            final Object[] result = new Object[1];
            runPluginCode(() -> result[0] = op.get());
            @SuppressWarnings("unchecked") final T r = (T) result[0];
            return r;
        }
        return Islands.stopTheWorld(op);
    }

    public static void isolateRun(final Runnable op) {
        isolate(() -> {
            op.run();
            return null;
        });
    }

    /**
     * An entity about to tick on an island: runs {@code tick} with the world paused (a target, owner, leash holder or
     * memory past the limit, or moved far by a pause) or as plugin code (its class or controls come from a plugin) and
     * returns true; returns false if it ticks normally.
     */
    public static boolean isolateEntity(final net.minecraft.world.entity.Entity e, final Runnable tick) {
        if (!Islands.mustStop()) {
            return false;
        }
        if ((e.level() instanceof net.minecraft.server.level.ServerLevel l && e.diffluxDisplaced == l.diffluxStamp) || Reach.linksFar(e)) {
            Islands.stopTheWorldRun(tick);
            return true;
        }
        // plugin code at the Minecraft (NMS) level reads and changes entities directly, past any ownership check: it
        // always runs with the world paused, also in plugin lock mode
        if (mustStopForClass(e.getClass()) || (e instanceof net.minecraft.world.entity.Mob m && m.diffluxPluginControls())) {
            Islands.stopTheWorldRun(tick);
            return true;
        }
        return false;
    }

    /** Plugin code is about to use entity {@code e}: pause the world first if it lies past this thread's limit. */
    public static <E extends net.minecraft.world.entity.Entity> E claimed(final E e) {
        if (e != null && Islands.inPluginCode()) {
            final int cx = net.minecraft.util.Mth.floor(e.getX()) >> 4, cz = net.minecraft.util.Mth.floor(e.getZ()) >> 4;
            if (!Reach.ok(e.level(), cx, cz, cx, cz, true)) {
                Islands.escalate();
            }
        }
        return e;
    }

    /**
     * After plugin code ran for an entity event (or set a mob's target): if the entity's target, owner, leash holder or
     * memory now lies past the limit, the rest of this unit of work runs with the world paused.
     */
    public static void afterPluginEvent(final org.bukkit.event.Event event) {
        if (event instanceof org.bukkit.event.entity.EntityEvent ee && Islands.mustStop()
                && ee.getEntity() instanceof org.bukkit.craftbukkit.entity.CraftEntity ce) {
            recheckLinks(ce.getHandleRaw());
        }
    }

    public static void recheckLinks(final net.minecraft.world.entity.Entity e) {
        if (e != null && Islands.mustStop() && Reach.linksFar(e)) {
            Islands.stopTheWorldKeep(() -> null);
        }
    }

    /** Plugin code is about to use chunks [minCX..maxCX] x [minCZ..maxCZ]: pause the world first if they lie past the limit. */
    public static void claim(final net.minecraft.world.level.Level level, final int minCX, final int minCZ, final int maxCX, final int maxCZ) {
        if (Islands.inPluginCode() && !Reach.ok(level, minCX, minCZ, maxCX, maxCZ, true)) {
            Islands.escalate();
        }
    }

    /** Plugin code is about to read a whole world (all its entities): pause the world first. */
    public static void claimWorld() {
        if (Islands.inPluginCode()) {
            Islands.escalate();
        }
    }

    static String slowCallSummary() {
        if (SLOW_CALLS.isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder(" slowPluginCalls=");
        SLOW_CALLS.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum())).limit(8)
                .forEach(e -> sb.append(e.getKey()).append(':').append(e.getValue().sum()).append(','));
        sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    static String pluginLockSummary() {
        return PLUGIN_LOCK ? " pluginLock=on pluginRuns=" + PLUGIN_RUNS.sum() + " pluginWaits=" + PLUGIN_WAITS.sum()
                + " pluginHandoffs=" + PLUGIN_HANDOFFS.sum() + " pluginLockHeldMs=" + LOCK_HELD_NANOS.sum() / 1_000_000L
                + " pluginLockWaitMs=" + LOCK_WAIT_NANOS.sum() / 1_000_000L : "";
    }

    // ---------------------------------------------------------------- pauses per plugin

    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder> PAUSES = new java.util.concurrent.ConcurrentHashMap<>();

    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder> PAUSES_BY_EVENT = new java.util.concurrent.ConcurrentHashMap<>();

    /** An event stopped the world for these listeners: counts the event, and one pause for each plugin that needed it. */
    public static void countPause(final org.bukkit.event.Event event, final RegisteredListener[] listeners) {
        PAUSES_BY_EVENT.computeIfAbsent(event.getEventName(), k -> new java.util.concurrent.atomic.LongAdder()).increment();
        Plugin last = null;
        for (final RegisteredListener l : listeners) {
            final Plugin p = l.getPlugin();
            if (p != last && p.isEnabled() && !islandSafe(p) && !safeListener(p, event)) {
                PAUSES.computeIfAbsent(p.getName(), k -> new java.util.concurrent.atomic.LongAdder()).increment();
                last = p;
            }
        }
    }

    /**
     * {@code -Ddifflux.islandSafeListeners=Plugin:EventName,...}: the server owner trusts these plugins' listeners for
     * these events to be island-safe (they read only the event and the plugin's own state, for example). Names are
     * case-insensitive; the event name is the class's simple name, as in {@code pausesByEvent}.
     */
    private static final Map<String, Set<String>> SAFE_LISTENERS = listenerNames(System.getProperty("difflux.islandSafeListeners", ""));

    private static Map<String, Set<String>> listenerNames(final String v) {
        final Map<String, Set<String>> m = new java.util.HashMap<>();
        for (final String n : v.split(",")) {
            final int i = n.indexOf(':');
            if (i > 0 && i < n.length() - 1) {
                m.computeIfAbsent(n.substring(0, i).trim().toLowerCase(java.util.Locale.ROOT), k -> new HashSet<>())
                        .add(n.substring(i + 1).trim().toLowerCase(java.util.Locale.ROOT));
            }
        }
        return m;
    }

    private static final java.util.concurrent.ConcurrentHashMap<Plugin, Set<String>> SAFE_LISTENERS_BY_PLUGIN = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Events whose listeners a plugin trusts: {@code difflux-island-safe-events: [BlockPhysicsEvent, ...]} in its
     * plugin.yml or paper-plugin.yml (its author's promise), plus the server owner's -Ddifflux.islandSafeListeners.
     */
    private static Set<String> safeEvents(final Plugin plugin) {
        final Set<String> out = new HashSet<>(SAFE_LISTENERS.getOrDefault(plugin.getName().toLowerCase(java.util.Locale.ROOT), Set.of()));
        if (plugin instanceof JavaPlugin jp && !FORCE_UNSAFE.contains(plugin.getName().toLowerCase(java.util.Locale.ROOT))) {
            for (final String file : Arrays.asList("paper-plugin.yml", "plugin.yml")) {
                try (InputStream in = jp.getResource(file)) {
                    if (in != null && new org.yaml.snakeyaml.Yaml().load(new InputStreamReader(in, StandardCharsets.UTF_8)) instanceof Map<?, ?> map
                            && map.get("difflux-island-safe-events") instanceof java.util.List<?> list) {
                        for (final Object o : list) {
                            if (o != null) {
                                out.add(o.toString().trim().toLowerCase(java.util.Locale.ROOT));
                            }
                        }
                    }
                } catch (final Exception ignored) {
                    // unreadable descriptor: nothing trusted
                }
            }
        }
        return out.isEmpty() ? Set.of() : out;
    }

    private static boolean safeListener(final Plugin p, final org.bukkit.event.Event event) {
        final Set<String> events = SAFE_LISTENERS_BY_PLUGIN.computeIfAbsent(p, PluginSafety::safeEvents);
        if (events.isEmpty()) {
            return false;
        }
        final String name = event.getEventName();
        for (final String e : events) {
            if (e.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /** " pausesByPlugin=A:n,B:m" for the plugins whose listeners stopped the world most, or "". */
    public static String pauseSummary() {
        if (PAUSES.isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder(" pausesByPlugin=");
        PAUSES.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum())).limit(8)
                .forEach(e -> sb.append(e.getKey()).append(':').append(e.getValue().sum()).append(','));
        sb.setLength(sb.length() - 1);
        sb.append(" pausesByEvent=");
        PAUSES_BY_EVENT.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum())).limit(8)
                .forEach(e -> sb.append(e.getKey()).append(':').append(e.getValue().sum()).append(','));
        sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    /** True when every enabled listener belongs to an island-safe plugin or is trusted for this event. */
    public static boolean allIslandSafe(final org.bukkit.event.Event event, final RegisteredListener[] listeners) {
        for (final RegisteredListener l : listeners) {
            final Plugin p = l.getPlugin();
            if (p.isEnabled() && !islandSafe(p) && !safeListener(p, event)) {
                return false;
            }
        }
        return true;
    }
}
