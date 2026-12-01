package difflux;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
    private static final Map<Plugin, Boolean> CACHE = new ConcurrentHashMap<>();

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

    public static boolean islandSafe(final Plugin plugin) {
        return CACHE.computeIfAbsent(plugin, PluginSafety::compute);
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
        for (final String file : Arrays.asList("paper-plugin.yml", "plugin.yml")) {
            try (InputStream in = jp.getResource(file)) {
                if (in == null) {
                    continue;
                }
                final Object root = new org.yaml.snakeyaml.Yaml().load(new InputStreamReader(in, StandardCharsets.UTF_8));
                if (root instanceof Map<?, ?> map) {
                    return Boolean.TRUE.equals(map.get("difflux-island-safe")) || (TRUST_FOLIA && Boolean.TRUE.equals(map.get("folia-supported")));
                }
            } catch (final Exception ignored) {
                return false;
            }
        }
        return false;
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
