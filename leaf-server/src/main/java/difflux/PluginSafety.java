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
        if (!Islands.mustStop()) {
            return false;
        }
        if (Islands.mustStopChecker()) {
            return true;
        }
        final Plugin p = OWNER.get(pluginObject.getClass());
        return p == null || !islandSafe(p);
    }

    // ---------------------------------------------------------------- plugin code outside events

    /** True for classes loaded by a plugin (custom entities, NMS goals and behaviours). */
    private static final ClassValue<Plugin> PLUGIN_CLASS = new ClassValue<>() {
        @Override
        protected Plugin computeValue(final Class<?> type) {
            try {
                return JavaPlugin.getProvidingPlugin(type);
            } catch (final Throwable t) {
                return null;
            }
        }
    };

    /** True for a class loaded by a plugin that is not island-safe. */
    public static boolean isUnsafePluginClass(final Class<?> type) {
        final Plugin p = PLUGIN_CLASS.get(type);
        return p != null && !islandSafe(p);
    }

    /**
     * Plugin code that island code reaches through Minecraft's own classes (a custom entity class, a goal or brain
     * behaviour added through NMS): true when it must run with the world stopped.
     */
    public static boolean mustStopForClass(final Class<?> type) {
        final Plugin p = PLUGIN_CLASS.get(type);
        return p != null && Islands.mustStop() && (Islands.mustStopChecker() || !islandSafe(p)); // only classes loaded by a plugin
    }

    // ---------------------------------------------------------------- pauses per plugin

    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder> PAUSES = new java.util.concurrent.ConcurrentHashMap<>();

    /** An event stopped the world for these listeners: counts one pause for each plugin that isn't island-safe. */
    public static void countPause(final RegisteredListener[] listeners) {
        Plugin last = null;
        for (final RegisteredListener l : listeners) {
            final Plugin p = l.getPlugin();
            if (p != last && p.isEnabled() && !islandSafe(p)) {
                PAUSES.computeIfAbsent(p.getName(), k -> new java.util.concurrent.atomic.LongAdder()).increment();
                last = p;
            }
        }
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
        return sb.toString();
    }

    /** True when every enabled listener belongs to an island-safe plugin. */
    public static boolean allIslandSafe(final RegisteredListener[] listeners) {
        for (final RegisteredListener l : listeners) {
            final Plugin p = l.getPlugin();
            if (p.isEnabled() && !islandSafe(p)) {
                return false;
            }
        }
        return true;
    }
}
