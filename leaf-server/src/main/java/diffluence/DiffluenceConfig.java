package diffluence;

/**
 * Diffluence feature switches. Every feature is exact (observably identical to Paper) unless its
 * documentation says otherwise; exact features default ON, anything else defaults OFF.
 *
 * <p>Values come from JVM system properties ({@code -Ddiffluence.<name>=true|false}) and are read once.
 * {@code -Ddiffluence.disable=true} turns every feature off (stock Paper behaviour and code paths).
 */
public final class DiffluenceConfig {
    private DiffluenceConfig() {
    }

    public static final boolean DISABLE_ALL = Boolean.getBoolean("diffluence.disable");

    /** Verification modes compare every optimized answer with the vanilla computation (slow; testing only). */
    public static final boolean VERIFY = !DISABLE_ALL && Boolean.getBoolean("diffluence.verify");

    public static boolean flag(final String name, final boolean def) {
        if (DISABLE_ALL) {
            return false;
        }
        final String v = System.getProperty("diffluence." + name);
        return v == null ? def : Boolean.parseBoolean(v);
    }
}
