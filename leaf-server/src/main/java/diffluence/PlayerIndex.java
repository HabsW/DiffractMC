package diffluence;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.targeting.TargetingConditions;
import net.minecraft.world.entity.player.Player;

import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

/**
 * Exact per-level nearest-player index (F1).
 *
 * <p>Vanilla answers every "nearest player" / "any player near" query with a linear scan over
 * {@code level.players()}, evaluating the predicate for every player. With many players that is
 * O(mobs x players) per tick (despawn checks, natural spawning, mob targeting, tempt goals).
 *
 * <p>This index returns <b>exactly</b> the vanilla answer:
 * <ul>
 *   <li>Players are sorted by x at build time; a query visits only players inside a horizontal
 *       box of half-width {@code h} that provably contains every player the vanilla scan could
 *       select. Candidates are then visited in {@code players()} list order with the vanilla
 *       comparison code, so ties and NaN behave identically.</li>
 *   <li>Unbounded queries ({@code range < 0}) are answered only when the best candidate is within
 *       {@code h}; otherwise the vanilla scan runs.</li>
 *   <li>The index is rebuilt lazily whenever any player moved or any players list changed
 *       ({@link #EPOCH}); positions used for the box test therefore equal live positions.</li>
 *   <li>Skipped players only miss pure predicate calls (EntitySelector / TargetingConditions
 *       checks before the range test); line-of-sight (which mutates Sensing) is only reached
 *       after the range test in vanilla, so it is never skipped for an eligible player.</li>
 * </ul>
 * Off-thread calls, small player counts and any doubt fall back to the vanilla scan (I-8).
 */
public final class PlayerIndex {
    /**
     * Bumped on any ServerPlayer position change and any level players-list change. Volatile: on Difflux island threads
     * bump and read it (a lost increment doesn't matter, the value still changes).
     */
    public static volatile long EPOCH;
    /** Unbounded nearest queries are answered from the index when the best is within this distance. */
    static final double UNBOUNDED_COVER = 128.0;
    static final int MIN_PLAYERS = 8;
    /** Upper clamp of {@code LivingEntity.getVisibilityPercent} (26.3: {@code Mth.clamp(v, 0.0, 10.0)}). */
    static final double MAX_VISIBILITY = 10.0;

    private static final class Cfg {
        static final boolean ENABLED = DiffluenceConfig.flag("nearPlayerIndex", true);
        static final boolean VERIFY = ENABLED && DiffluenceConfig.VERIFY;
        static final boolean UNBOUNDED = ENABLED && DiffluenceConfig.flag("nearPlayerUnbounded", true); // F8
    }

    // metrics (main thread)
    public static long queries, answered, fallbacks, rebuilds, verified, mismatches, predicateCallsSaved;

    private final ServerLevel level;
    private long builtEpoch = -1;
    private int n;
    private ServerPlayer[] snapshot = new ServerPlayer[0];
    private int[] order = new int[0];      // player indices sorted by x
    private double[] xs = new double[0];   // x of order[k]
    private double[] zs = new double[0];   // z of player index i
    private long[] bits = new long[1];
    // Difflux start - island threads query the index concurrently: read-only index, per-thread scratch
    private static final class Scratch {
        long[] bits = new long[1];
        boolean lastAnswered;
    }

    private final Scratch mainScratch = new Scratch();
    private static final ThreadLocal<Scratch> ISLAND_SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private Scratch scratch() {
        return difflux.Islands.PARALLEL && Thread.currentThread() instanceof difflux.IslandThread ? ISLAND_SCRATCH.get() : this.mainScratch;
    }

    private long[] bitsFor(final Scratch sc) {
        final int words = (this.snapshot.length + 63) >>> 6;
        if (sc.bits.length < words) {
            sc.bits = new long[words];
        }
        return sc.bits;
    }

    /** Called on the tick thread before an island phase: afterwards the index is only read. */
    public void prepareForIslands() {
        this.usable();
    }
    // Difflux end
    private boolean allFinite;

    public PlayerIndex(final ServerLevel level) {
        this.level = level;
    }

    public static boolean enabled() {
        return Cfg.ENABLED;
    }

    public static boolean verify() {
        return Cfg.VERIFY;
    }

    public static void onPlayerListChanged() {
        EPOCH++;
    }

    private boolean usable() {
        final List<ServerPlayer> players = this.level.players();
        final int size = players.size();
        if (size < MIN_PLAYERS || !this.level.getServer().isSameThread()) {
            return false;
        }
        if (difflux.Islands.PARALLEL) { // Difflux - read-only while islands run; stale (a riding player moved) = fall back
            return this.builtEpoch == EPOCH && size == this.n && this.allFinite;
        }
        if (this.builtEpoch != EPOCH || size != this.n) {
            this.rebuild(players);
        }
        return this.allFinite;
    }

    private void rebuild(final List<ServerPlayer> players) {
        final int size = players.size();
        if (this.snapshot.length < size) {
            final int cap = Math.max(size, this.snapshot.length * 2);
            this.snapshot = new ServerPlayer[cap];
            this.order = new int[cap];
            this.xs = new double[cap];
            this.zs = new double[cap];
            this.bits = new long[(cap + 63) >>> 6]; // unused by Difflux (per-thread scratch)
        }
        boolean finite = true;
        for (int i = 0; i < size; ++i) {
            final ServerPlayer p = players.get(i);
            this.snapshot[i] = p;
            final double px = p.getX(), py = p.getY(), pz = p.getZ();
            finite &= Double.isFinite(px) && Double.isFinite(py) && Double.isFinite(pz);
            this.zs[i] = pz;
            // insertion sort of indices by x (stable on index); size is small
            int k = i - 1;
            while (k >= 0 && this.xs[k] > px) {
                this.xs[k + 1] = this.xs[k];
                this.order[k + 1] = this.order[k];
                k--;
            }
            this.xs[k + 1] = px;
            this.order[k + 1] = i;
        }
        Arrays.fill(this.snapshot, size, this.snapshot.length, null);
        this.n = size;
        // vanilla would select a NaN-distance player if it came first; never answer in that case
        this.allFinite = finite;
        this.builtEpoch = EPOCH;
        rebuilds++;
    }

    /** Marks candidate bits for players with |dx| <= h and |dz| <= h. Returns false if any coordinate is non-finite. */
    private boolean gather(final double x, final double z, final double h) {
        final long[] b = this.bitsFor(this.scratch()); // Difflux
        final int words = (this.n + 63) >>> 6;
        for (int w = 0; w < words; ++w) b[w] = 0L;
        if (!(Double.isFinite(x) && Double.isFinite(z))) {
            return false;
        }
        // NaN player coordinates sort last (Double.compare) and never satisfy the box test; the vanilla
        // comparison would never select them either (NaN distance comparisons are false).
        final double lo = x - h, hi = x + h;
        int a = 0, c = this.n;
        while (a < c) { // first k with xs[k] >= lo
            final int m = (a + c) >>> 1;
            if (this.xs[m] < lo) a = m + 1; else c = m;
        }
        for (int k = a; k < this.n; ++k) {
            final double px = this.xs[k];
            if (!(px <= hi)) break;
            final int i = this.order[k];
            final double dz = this.zs[i] - z;
            if (dz <= h && dz >= -h) {
                b[i >>> 6] |= 1L << (i & 63);
            }
        }
        return true;
    }

    private static final Player FALLBACK = null;

    /** Vanilla selectors that are pure on players, so visiting players in a different order or skipping them is unobservable. */
    private static boolean isPure(final Predicate<Entity> predicate) {
        return predicate == null || predicate == EntitySelector.NO_SPECTATORS || predicate == EntitySelector.NO_CREATIVE_OR_SPECTATOR
            || predicate == EntitySelector.PLAYER_AFFECTS_SPAWNING || predicate == EntitySelector.ENTITY_STILL_ALIVE
            || predicate == EntitySelector.LIVING_ENTITY_STILL_ALIVE;
    }

    /**
     * F8: exact unbounded {@code getNearestPlayer} (range &lt; 0). Vanilla returns the eligible player with the smallest
     * {@code distanceToSqr}, the lowest {@code players()} index among equal distances. Players are visited outward from
     * the query x in x-sorted order, always the closer side first, and the search stops once the next {@code dx*dx}
     * exceeds the best distance: {@code distanceToSqr} computes {@code (dx*dx + dy*dy) + dz*dz} from the same
     * {@code dx}, and rounding is monotone, so that player and every farther one has a larger distance. Ties keep the
     * lower list index. Non-finite queries fall back (vanilla's NaN handling depends on list order).
     */
    private Player nearestUnbounded(final double x, final double y, final double z, final Predicate<Entity> predicate) {
        if (!(Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z))) {
            return FALLBACK;
        }
        final int n = this.n;
        final double[] xs = this.xs;
        final int[] order = this.order;
        final ServerPlayer[] snap = this.snapshot;
        int a = 0, c = n;
        while (a < c) { // first k with xs[k] >= x
            final int m = (a + c) >>> 1;
            if (xs[m] < x) a = m + 1; else c = m;
        }
        int l = a - 1, r = a, visited = 0, bestIdx = Integer.MAX_VALUE;
        double best = 0.0;
        Player result = null;
        while (l >= 0 || r < n) {
            final int k;
            final double adx;
            if (r >= n || (l >= 0 && x - xs[l] <= xs[r] - x)) {
                k = l--;
                adx = x - xs[k];
            } else {
                k = r++;
                adx = xs[k] - x;
            }
            if (result != null && adx * adx > best) {
                break; // the other side's next |dx| is at least as large
            }
            visited++;
            final int i = order[k];
            final ServerPlayer player = snap[i];
            if (predicate == null || predicate.test(player)) {
                final double dist = player.distanceToSqr(x, y, z);
                if (result == null || dist < best || (dist == best && i < bestIdx)) {
                    best = dist;
                    bestIdx = i;
                    result = player;
                }
            }
        }
        predicateCallsSaved += n - visited;
        this.scratch().lastAnswered = true;
        return result;
    }

    /** Exact {@code EntityGetter.getNearestPlayer(x,y,z,range,predicate)}; sets {@link #lastAnswered}. */
    private Player nearestImpl(final double x, final double y, final double z, final double range, final Predicate<Entity> predicate) {
        this.scratch().lastAnswered = false;
        if (range < 0.0 && Cfg.UNBOUNDED && isPure(predicate)) {
            return this.nearestUnbounded(x, y, z, predicate);
        }
        final double h = range < 0.0 ? UNBOUNDED_COVER : range;
        if (!(h <= UNBOUNDED_COVER) || !this.gather(x, z, h)) {
            return FALLBACK;
        }
        double best = -1.0;
        Player result = null;
        final long[] b = this.bitsFor(this.scratch()); // Difflux
        final ServerPlayer[] snap = this.snapshot;
        int visited = 0;
        for (int w = 0, words = (this.n + 63) >>> 6; w < words; ++w) {
            long word = b[w];
            while (word != 0L) {
                final int i = (w << 6) + Long.numberOfTrailingZeros(word);
                word &= word - 1L;
                final ServerPlayer player = snap[i];
                visited++;
                if (predicate == null || predicate.test(player)) {
                    final double dist = player.distanceToSqr(x, y, z);
                    if ((range < 0.0 || dist < range * range) && (best == -1.0 || dist < best)) {
                        best = dist;
                        result = player;
                    }
                }
            }
        }
        if (range < 0.0 && (result == null || !(best <= UNBOUNDED_COVER * UNBOUNDED_COVER))) {
            return FALLBACK; // nearest might be outside the covered box
        }
        predicateCallsSaved += this.n - visited;
        this.scratch().lastAnswered = true;
        return result;
    }

    /** ServerLevel.getNearestPlayer(x,y,z,range,predicate) entry. Returns null with lastAnswered=false on fallback. */
    public Player nearest(final double x, final double y, final double z, final double range, final Predicate<Entity> predicate) {
        queries++;
        if (!this.usable()) {
            this.scratch().lastAnswered = false;
            fallbacks++;
            return null;
        }
        final Player r = this.nearestImpl(x, y, z, range, predicate);
        if (!this.scratch().lastAnswered) {
            fallbacks++;
            return null;
        }
        answered++;
        if (Cfg.VERIFY) {
            final Player ref = scanNearest(this.level.players(), x, y, z, range, predicate);
            verified++;
            if (ref != r) {
                mismatch("nearest", x, y, z, range, r, ref);
                return ref;
            }
        }
        return r;
    }

    public boolean answeredLast() {
        return this.scratch().lastAnswered;
    }

    /**
     * Exact {@code ServerEntityGetter.getNearestEntity(players(), conditions, source, x, y, z)} when
     * conditions carry a positive range and a non-null source (eligibility is bounded around source).
     */
    public Player nearestTargeting(final TargetingConditions conditions, final LivingEntity source, final double x, final double y, final double z) {
        queries++;
        this.scratch().lastAnswered = false;
        final double range = conditions.diffluenceRange();
        if (source == null || !(range > 0.0) || !this.usable()) {
            fallbacks++;
            return null;
        }
        // vanilla: visibilityDistance = max(range * modifier, 2); modifier = getVisibilityPercent(...) is clamped to
        // [0, MAX_VISIBILITY] (26.3: data-driven MOB_VISIBILITY can exceed 1), or exactly 1 when invisibility isn't tested
        final double h = Math.max(range * (conditions.diffluenceTestInvisible() ? MAX_VISIBILITY : 1.0), 2.0);
        if (!(h < Double.POSITIVE_INFINITY) || !this.gather(source.getX(), source.getZ(), h)) {
            fallbacks++;
            return null;
        }
        double best = -1.0;
        Player result = null;
        final long[] b = this.bitsFor(this.scratch()); // Difflux
        final ServerPlayer[] snap = this.snapshot;
        int visited = 0;
        for (int w = 0, words = (this.n + 63) >>> 6; w < words; ++w) {
            long word = b[w];
            while (word != 0L) {
                final int i = (w << 6) + Long.numberOfTrailingZeros(word);
                word &= word - 1L;
                final ServerPlayer player = snap[i];
                visited++;
                if (conditions.test(this.level, source, player)) {
                    final double dist = player.distanceToSqr(x, y, z);
                    if (best == -1.0 || dist < best) {
                        best = dist;
                        result = player;
                    }
                }
            }
        }
        predicateCallsSaved += this.n - visited;
        this.scratch().lastAnswered = true;
        answered++;
        if (Cfg.VERIFY) {
            // conditions.test may touch the Sensing line-of-sight cache; re-running it for in-range
            // players returns the cached value, and out-of-range players never reach the LOS check.
            final Player ref = scanTargeting(this.level, this.level.players(), conditions, source, x, y, z);
            verified++;
            if (ref != result) {
                mismatch("targeting", x, y, z, range, result, ref);
                return ref;
            }
        }
        return result;
    }

    /** Exact {@code hasNearbyAlivePlayer*}: any player satisfying predicate with dist < range^2. */
    public boolean anyWithin(final double x, final double y, final double z, final double range, final Predicate<Entity> predicate) {
        queries++;
        this.scratch().lastAnswered = false;
        if (!(range >= 0.0) || !(range <= UNBOUNDED_COVER) || !this.usable() || !this.gather(x, z, range)) {
            fallbacks++;
            return false;
        }
        boolean found = false;
        final long[] b = this.bitsFor(this.scratch()); // Difflux
        final ServerPlayer[] snap = this.snapshot;
        outer:
        for (int w = 0, words = (this.n + 63) >>> 6; w < words; ++w) {
            long word = b[w];
            while (word != 0L) {
                final int i = (w << 6) + Long.numberOfTrailingZeros(word);
                word &= word - 1L;
                final ServerPlayer player = snap[i];
                if (predicate.test(player)) {
                    final double d = player.distanceToSqr(x, y, z);
                    if (d < range * range) {
                        found = true;
                        break outer;
                    }
                }
            }
        }
        this.scratch().lastAnswered = true;
        answered++;
        if (Cfg.VERIFY) {
            boolean ref = false;
            for (Player p : this.level.players()) {
                if (predicate.test(p) && p.distanceToSqr(x, y, z) < range * range) { ref = true; break; }
            }
            verified++;
            if (ref != found) {
                mismatch("anyWithin", x, y, z, range, null, null);
                return ref;
            }
        }
        return found;
    }

    static Player scanNearest(final List<? extends Player> players, final double x, final double y, final double z, final double range, final Predicate<Entity> predicate) {
        double best = -1.0;
        Player result = null;
        for (Player player : players) {
            if (predicate == null || predicate.test(player)) {
                double dist = player.distanceToSqr(x, y, z);
                if ((range < 0.0 || dist < range * range) && (best == -1.0 || dist < best)) {
                    best = dist;
                    result = player;
                }
            }
        }
        return result;
    }

    static Player scanTargeting(final ServerLevel level, final List<? extends Player> players, final TargetingConditions conditions, final LivingEntity source, final double x, final double y, final double z) {
        double best = -1.0;
        Player result = null;
        for (Player entity : players) {
            if (conditions.test(level, source, entity)) {
                double dist = entity.distanceToSqr(x, y, z);
                if (best == -1.0 || dist < best) {
                    best = dist;
                    result = entity;
                }
            }
        }
        return result;
    }

    private static int loggedMismatches;

    private static void mismatch(final String kind, final double x, final double y, final double z, final double range, final Player got, final Player ref) {
        mismatches++;
        if (loggedMismatches++ < 20) {
            System.out.println("[Diffluence] verify nearPlayerIndex MISMATCH kind=" + kind + " at " + x + "," + y + "," + z + " range=" + range
                    + " got=" + (got == null ? "null" : got.getScoreboardName()) + " ref=" + (ref == null ? "null" : ref.getScoreboardName()));
        }
    }

    public static String statsLine() {
        return "nearPlayerIndex enabled=" + Cfg.ENABLED + " verify=" + Cfg.VERIFY + " queries=" + queries + " answered=" + answered
                + " fallbacks=" + fallbacks + " rebuilds=" + rebuilds + " verified=" + verified + " semFail=" + mismatches
                + " predicateCallsSaved=" + predicateCallsSaved;
    }

    /** Predicate used by vanilla {@code hasNearbyAlivePlayer}. */
    public static final Predicate<Entity> ALIVE_NON_SPECTATOR = e -> EntitySelector.NO_SPECTATORS.test(e) && EntitySelector.LIVING_ENTITY_STILL_ALIVE.test(e);
}
