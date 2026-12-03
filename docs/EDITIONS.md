# Editions

`diffract.yml` is created on first start:

```
edition: auto
```

`auto` picks **low** on 4 or fewer CPU threads and **high** otherwise (5 or more). `-Ddiffract.edition=low|high` overrides
the file.

## Both editions

Compared to Leaf as shipped:

- On: Leaf's DAB (mobs far from players run their AI less often; also exempt: allay, iron golem, warden, dragon,
  wither), biome cache, fewer useless entity packets,
  optimized powered rails, cactus survival check before growth, skipping inactive entities in `/execute`.
- Block face shapes are built when they're first used instead of at start (live heap after start 167 MB
  instead of 237 MB in one test). `-Ddiffract.warmShapeFaces=true` builds them at start like Paper.
- Locator Bar: moved players and mobs are collected and their waypoints updated once per tick, after the
  network phase, instead of on every position change. The arrows a client sees are the same, at most one tick
  later. `-Ddiffract.deferWaypoints=false` turns it off.
- Spawn cost lookups skip mob types that no biome gives a spawn cost.
- An empty server pauses after 60 seconds (`pause-when-empty-seconds` in `server.properties`, vanilla's
  default; Paper sets -1).
- bStats is off by default. There is no update check over the network; `/version` links to the releases page.
- Off: sleeping block entities (hoppers moved 4.6 times as many items), spawn throttling (far fewer
  axolotls), Leaf's mob-spawning, no-action-time and waypoint options (outside Paper's range in one run each,
  not cleared yet) and reusing the random-tick position (marked experimental by Leaf).

## low

- One tick thread, as in Paper and Leaf.
- Leaf's async pathfinding, async entity tracker and async mob spawning use the spare cores.
- Leaf's entity activation, random tick and mob despawn optimizations are on. Each passed the redstone test
  and the natural-world test on its own and together with the others.

## high

The multicore engine from [Difflux](https://github.com/HabsW/DiffluxMC):

- Everything that ticks (block ticks, fluids, crops, spawning, mobs, block entities) is grouped into islands:
  areas at least 128 blocks apart. Islands of all worlds tick at the same time on separate cores; inside an
  island everything runs in vanilla order.
- A busy island is split into a checkerboard of 32 or 64 block areas that tick in parallel, one colour at a
  time. Natural spawning in such an island searches for spawn spots on several cores but spawns the mobs in
  Paper's order, because nearby chunks share the mob cap.
- Each island reads and changes the world at most 64 blocks past its own area (less inside a checkerboard).
  Anything that reaches further pauses the other islands and runs alone: teleports, portals, command blocks,
  chunk loads, plugin listeners, long mob searches and paths (for example after raising a mob's follow range),
  big explosions, piston chains that leave the island, lightning rods, structure searches, beacons and conduits.
  A block, fluid, block entity or heightmap read, a block write or an entity added past the limit also runs with
  the others paused, until the end of that unit of work (one entity, one block tick), and is logged once. So does the tick of a mob whose target, owner or leash holder is past the limit, of a projectile whose
  thrower is, and of an entity a plugin moved far during the tick. `-Ddifflux.checkReach=true` logs other accesses
  past these limits too (for testing, slow).
- A pause can't deadlock on a lock (a `synchronized` monitor or a `java.util.concurrent` lock, also through chains of
  waiting threads). A pause that waits 5 seconds logs what the other island threads are doing. If an island fails,
  the others stop at their next safe point and the server crashes with the error, as Paper does.
- `/difflux` (ops) shows the island and pause counters, including the plugins and events that paused the world most
  (`pausesByPlugin=`, `pausesByEvent=`). The shutdown log prints the same line.
- Island threads: CPU cores - 1 (counted on Linux, max 15). Island and helper threads share the cores.
- The Locator Bar's per-player pass runs on the helper threads.
- Leaf's helpers that assume one tick thread are off while islands run: async pathfinding, async tracker,
  async mob spawning, parallel world ticking, biome cache, and Leaf's entity activation, random tick and despawn
  optimizations.

Differences from Paper in the high edition:

- Things happening at far-apart places in the same tick can happen in a different order.
- Raids, the dragon fight and the custom spawners (phantoms, patrols, cats, wandering traders) run before block
  ticks. What they spawn ticks the same tick, as in vanilla.
- The whole-world mob cap is counted at the start of the tick (per-player caps are exact).
- Needs Paper's default redstone implementation. With Eigencraft or Alternate Current a world ticks on one
  thread.

Plugins work without changes. Their event listeners and custom mob goals run one call at a time under a shared
lock and pause the other islands when they reach past their own (`-Ddifflux.pluginLock=false`: always paused, as
before 0.1.8). Plugins marked `difflux-island-safe: true` in `plugin.yml` run their listeners in parallel.
`folia-supported: true` alone doesn't count (`-Ddifflux.trustFoliaPlugins=true` changes that). Plugins that inject
their own tick loops into Minecraft's internals (NMS) are not supported on the high edition. Plugin code inside mob AI
runs with the other islands paused: custom entities, goals, brain behaviours and sensors, vanilla goals holding a
plugin's code (a target predicate, for example), movement, look and jump controls and navigation replaced by a
plugin, and classes from a plugin's libraries. Maps that a plugin draws are sent from the main thread.
`-Ddifflux.islandSafeListeners=Plugin:Event` trusts one plugin's listeners for one event (see
[DIFFLUX-PLUGINS.md](https://github.com/HabsW/DiffluxMC/blob/main/docs/DIFFLUX-PLUGINS.md)).

## Tests

Before a build is called done:

- Timing: pistons, sticky pistons with 1 to 5 tick pulses, observers, TNT, falling sand and dispensers at five sites,
  every tick for 120 ticks (11,590 lines): both editions equal to Paper.
- Redstone, hoppers, pistons, observers and water at six sites, 2,822 ticks, 217 counters vs Paper: only the
  number of loose items differs, and it differs between Paper runs too.
- Mob farm and spawner farms on a superflat world, natural spawns at the farm vs Paper (Paper: 222-244).
- A natural world with players, 3,600 ticks, three runs: every counter with 100+ events (spawns and despawns
  per mob type, crop growth, chunk loads, hopper moves) within 15% of Paper's range over six runs.
- Live memory after full GCs over 9 minutes of exploring players: grows like Paper's.
- 30 minutes with 100 players (high) and with 10 players on 2 cores (low): no errors.
