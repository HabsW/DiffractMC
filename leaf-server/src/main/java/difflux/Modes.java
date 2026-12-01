package difflux;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Difflux modes: presets for settings that trade exact Paper behaviour for speed. Plugins keep working in every mode.
 *
 * <p>Read once at startup from {@code difflux.yml} in the server folder (created on first start). A setting under
 * {@code overrides:} replaces the mode's value; {@code -Ddifflux.mode=...} and {@code -Ddifflux.<setting>=...}
 * replace both (also {@code -Ddifflux.dab.exempt=a,b}). A value that can't be read falls back to the mode's value.
 *
 * <ul>
 * <li>{@code normal}: no change (Paper behaviour plus Difflux's island threading).</li>
 * <li>{@code balanced}: entity activation checked every 4 ticks; mobs more than 48 blocks from every player run
 * their AI at most every 4 ticks.</li>
 * <li>{@code performance}: activation every 20 ticks; mob AI slows from 12 blocks on, down to every 20 ticks.</li>
 * </ul>
 */
public final class Modes {
    private static final Logger LOGGER = LoggerFactory.getLogger("Difflux");
    private static final String DEFAULT_EXEMPT = "villager,allay,axolotl,hoglin,zombified_piglin,goat,warden,iron_golem,ender_dragon,wither";
    public static final String MODE;
    /** Ticks between entity activation range checks (1 = Paper). */
    public static final int ACTIVATION_INTERVAL;
    /** Distance-based AI throttling for mobs far from players. */
    public static final boolean DAB;
    public static final int DAB_START_DISTANCE_SQ;
    public static final int DAB_MAX_INTERVAL;
    public static final int DAB_DISTANCE_SHIFT;
    /** Entity type ids (e.g. "villager") whose AI is never throttled. */
    public static final Set<String> DAB_EXEMPT;

    private static final String[][] PRESETS = {
        // setting,                          normal, balanced, performance
        {"entity-activation-check-interval", "1", "4", "20"},
        {"dab.enabled", "false", "true", "true"},
        {"dab.start-distance", "48", "48", "12"},
        {"dab.max-tick-interval", "1", "4", "20"},
        {"dab.distance-shift", "8", "8", "8"},
    };

    static {
        final Map<String, String> file = read(Path.of("difflux.yml"));
        String mode = System.getProperty("difflux.mode", file.getOrDefault("mode", "normal")).trim().toLowerCase(Locale.ROOT);
        int col = switch (mode) {
            case "normal" -> 1;
            case "balanced" -> 2;
            case "performance" -> 3;
            default -> {
                LOGGER.warn("Unknown Difflux mode '{}' in difflux.yml or -Ddifflux.mode, using normal", mode);
                yield 1;
            }
        };
        if (col == 1) mode = "normal";
        final Map<String, String> v = new HashMap<>();
        final Map<String, String> preset = new HashMap<>();
        for (final String[] row : PRESETS) {
            final String key = row[0];
            String value = file.getOrDefault("overrides." + key, row[col]);
            value = System.getProperty("difflux." + key, value);
            v.put(key, value.trim());
            preset.put(key, row[col]);
        }
        MODE = mode;
        ACTIVATION_INTERVAL = Math.max(1, readInt(v, preset, "entity-activation-check-interval"));
        DAB = Boolean.parseBoolean(v.get("dab.enabled"));
        final int start = Math.max(0, Math.min(46340, readInt(v, preset, "dab.start-distance"))); // start * start fits an int
        DAB_START_DISTANCE_SQ = start * start;
        DAB_MAX_INTERVAL = Math.max(1, readInt(v, preset, "dab.max-tick-interval"));
        DAB_DISTANCE_SHIFT = Math.max(0, Math.min(30, readInt(v, preset, "dab.distance-shift")));
        final String exempt = System.getProperty("difflux.dab.exempt", file.getOrDefault("overrides.dab.exempt", DEFAULT_EXEMPT));
        final Set<String> ids = new HashSet<>();
        for (final String id : exempt.split(",")) {
            final String t = id.trim().toLowerCase(Locale.ROOT);
            if (!t.isEmpty()) {
                ids.add(t.startsWith("minecraft:") ? t.substring("minecraft:".length()) : t);
            }
        }
        DAB_EXEMPT = Set.copyOf(ids);
        LOGGER.info("Difflux mode {}: activation every {} tick(s), {}", MODE, ACTIVATION_INTERVAL,
                DAB ? "distant mob AI throttled from " + start + " blocks, max every " + DAB_MAX_INTERVAL + " ticks"
                        : "mob AI not throttled");
    }

    private static int readInt(final Map<String, String> v, final Map<String, String> preset, final String key) {
        try {
            return Integer.parseInt(v.get(key));
        } catch (final NumberFormatException e) {
            LOGGER.warn("Difflux setting {} = '{}' is not a number, using {}", key, v.get(key), preset.get(key));
            return Integer.parseInt(preset.get(key));
        }
    }

    private Modes() {
    }

    /** AI tick interval for a mob at the given squared distance to the nearest player. */
    public static int aiInterval(final double distanceSq) {
        if (distanceSq <= DAB_START_DISTANCE_SQ) return 1;
        return Math.max(1, Math.min(((int) Math.min(distanceSq, Integer.MAX_VALUE)) >> DAB_DISTANCE_SHIFT, DAB_MAX_INTERVAL));
    }

    /** Minimal reader for difflux.yml: top-level "key: value" and one level under "overrides:" (dots kept). */
    private static Map<String, String> read(final Path path) {
        final Map<String, String> out = new HashMap<>();
        try {
            if (!Files.exists(path)) {
                return out; // Diffract - no difflux.yml: Diffract uses the normal mode (Leaf has its own brain activation)
            }
            String section = "";
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                final int hash = line.indexOf('#');
                if (hash >= 0) line = line.substring(0, hash);
                if (line.isBlank()) continue;
                final boolean indented = Character.isWhitespace(line.charAt(0));
                line = line.trim();
                final int colon = line.indexOf(':');
                if (colon < 0) continue;
                final String key = line.substring(0, colon).trim();
                final String value = line.substring(colon + 1).trim();
                if (!indented) {
                    section = value.isEmpty() ? key : "";
                    if (!value.isEmpty()) out.put(key, value);
                } else if (!section.isEmpty() && !value.isEmpty()) {
                    out.put(section + "." + key, value);
                }
            }
        } catch (final IOException | RuntimeException e) {
            LOGGER.warn("Could not read difflux.yml, using normal mode: {}", e.toString());
        }
        return out;
    }

    private static final String DEFAULT_FILE = """
            # Difflux mode: normal, balanced or performance. Plugins keep working in every mode.
            #   normal       Paper behaviour (plus Difflux's multicore ticking)
            #   balanced     entity activation checked every 4 ticks, mobs far from players (48+ blocks) run AI less often
            #   performance  activation every 20 ticks, mob AI slows from 12 blocks on; for survival servers,
            #                technical farms that depend on far-away mob AI can run slower
            mode: normal

            # Override single settings of the mode (remove the # to use one):
            overrides:
              # entity-activation-check-interval: 1
              # dab.enabled: false
              # dab.start-distance: 48
              # dab.max-tick-interval: 1
              # dab.distance-shift: 8
              # dab.exempt: villager,allay,axolotl,hoglin,zombified_piglin,goat,warden,iron_golem,ender_dragon,wither
            """;
}
