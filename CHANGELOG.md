# Changelog

## 0.1.10 (Leaf 26.3, Paper 26.3)

- High edition: fixed a crash (`Cannot read field "nearbyPlayers"`, `ChunkMap.diffluenceParallelTrackerTick`): a mob
  walked from the Nether to the overworld through a portal and despawned in the same tick because no overworld player
  was near. Bookkeeping that waits for the end of the multicore part now runs in the order it happened across all
  worlds, before any world goes on
- High edition: a removed entity that is still listed for tracking is dropped with a warning instead of crashing the
  server
- High edition: block events, scheduled-tick checks and path updates caused in another world (a portal built there by
  an arriving mob) go to that world; before, they were filed under the world the mob came from

## 0.1.9 (Leaf 26.3, Paper 26.3)

- High edition: an exception in island code makes only that world tick single-threaded; while anything ticks
  single-threaded until restart, the console says so every 5 minutes and `/difflux` shows it first
- High edition: a pause waits for threads that are still running (slow plugin code) and only goes on without
  threads stuck on something it can't trace; threads that ran on during another thread's pause park again at their
  next block or entity access
- High edition: plugin listeners slower than 100 ms while islands tick are logged with the plugin; `/difflux` shows
  plugin lock held and wait times
- High edition: plugin code looking up a far entity by id or UUID through Minecraft's methods pauses first

## 0.1.8 (Leaf 26.3, Paper 26.3)

- High edition: the shared plugin lock is on by default (`-Ddifflux.pluginLock=false` turns it off); with 100
  players and 40 plugins it ran 44.6 ms vs 45.4 ms and had fewer ticks over 50 ms
- High edition: an exception in island code is logged and the server ticks single-threaded instead of crashing
  (`-Ddifflux.onFailure=crash` keeps Paper's behaviour); a pause stuck for 10 seconds goes on single-threaded
  instead of freezing; `/difflux` shows the single-threaded share of the tick and any fallback
- High edition: NMS-level plugin code runs paused, also with the plugin lock; far entity changes by plugin code
  through Minecraft's methods pause first; a far target set by a listener makes the rest of the unit run paused
- README: latest numbers, "Don't use this if", going back to Paper

## 0.1.7 (Leaf 26.3, Paper 26.3)

- High edition, shared plugin lock: also covers plugin mob goals, brain behaviours, custom entities, replaced mob
  controls and statistic listeners; a pause started by plugin code ends when it returns; interleaved plugin calls are
  logged once
- High edition: listeners of island-safe plugins run inline everywhere, with ownership checks
- Compile and start checked only; tests to follow

## 0.1.6 (Leaf 26.3, Paper 26.3)

- New, opt-in for the high edition: `-Ddifflux.pluginLock=true` runs listeners of plugins that aren't island-safe on
  the island thread under one shared lock instead of pausing the world; plugin code pauses the world only when it
  reaches past its island
- High edition: far-link checks also cover brain memories, the last attacker and the owners of TNT, evoker fangs,
  effect clouds and vexes

## 0.1.5 (Leaf 26.3, Paper 26.3)

- High edition: a pause for a read or write past an island's limit lasts until the end of that unit of work; block
  entity and heightmap reads are checked too
- High edition: the plugin-code scan also looks into collections, maps and arrays; plugin authors can list
  island-safe events in plugin.yml (`difflux-island-safe-events`)
- `/difflux` shows read and write pauses
- Short tests only; longer soaks still to come

## 0.1.4 (Leaf 26.3, Paper 26.3)

- High edition: block and fluid reads past an island's limit run with the other islands paused (before, only writes
  were checked); mobs whose target, owner or leash holder is past the limit, and projectiles whose thrower is, too
- High edition: plugin code inside vanilla mob AI (a goal holding a plugin's predicate, controls or navigation replaced
  by a plugin, classes from a plugin's libraries) runs with the other islands paused; plugin map renderers run on the
  main thread
- High edition: pauses can't deadlock on java.util.concurrent locks, chains of waiting threads, or code that fires
  an event while holding a lock the running pause waits for; a pause that waits 5 seconds logs what the other island
  threads are doing
- New `/difflux` command with island and pause counters; `-Ddifflux.islandSafeListeners=Plugin:Event`
- About the same speed as 0.1.3: crowd 15.4 ms (0.1.3: 15.2, one run each)

## 0.1.3 (Leaf 26.3, Paper 26.3)

- High edition, fixed a possible freeze: a plugin listening to statistic changes could stop the world while another
  island waited for the same player's statistics (since 0.1.2)
- High edition: a pause can no longer deadlock on a lock held by the thread that pauses the world
- High edition: custom entities, goals, brain behaviours and sensors that plugins add through NMS run with the other
  islands paused; block writes and entities added past an island's limit too (logged once)
- High edition: if an island fails, the others stop at their next safe point before the crash, as Paper does
- High edition: island threads default to CPU cores - 1 (Linux counts cores); island and helper threads share the
  cores; waiting threads spin about as long as recent pauses; phantoms, patrols, cats and traders tick the same tick
- The shutdown log names the plugins that paused the world most
- About the same speed as 0.1.2: crowd 16.6 ms (0.1.2: 16.1), spread 15.0 ms (15.2), low2 16.4 ms (16.6). Crowd
  with 40 plugins: 47.2 ms, Paper 120.5 ms

## 0.1.2 (Leaf 26.3, Paper 26.3)

- High edition, fixed timing: pistons, TNT, falling blocks and other things created during a tick were one tick late,
  and short pulses into sticky pistons could end differently. Now equal to Paper tick by tick, in both editions
- High edition, fixed: DAB ignored distances with 4 or more players; RidableMoveEvent never fired; per-world tick times
  were zero; an interrupted tick thread could hang the server
- High edition, fixed: shared state several areas could change at once (loot randomness, TNT and projectile limits,
  stats, per-player mob caps, bow ammo, Purpur formulas), parallel world ticking is forced off
- DAB also exempts allays, iron golems, wardens, the dragon and the wither
- `/leaf reload` runs between ticks; unloaded worlds no longer stay in memory
- start.sh finds the jar and uses 6 GB on bigger machines, `/version` shows the Diffract version, no more `difflux.yml`
- About the same speed as 0.1.1: 100 players in one town 15.8 ms (0.1.1: 15.2), 200 players far apart 13.9 ms (13.9),
  low edition on 2 weak cores 15.3 ms (15.2)

## 0.1.1 (Leaf 26.3, Paper 26.3)

- High edition: island code that would reach more than 64 blocks past its area now pauses the other islands
  first (long mob searches and paths, for example after raising a mob's follow range, big explosions, piston
  chains, far teleports and very fast entities, lightning rods, structure searches, large beacons and conduits,
  the dragon's gateway). Before, these could touch another island while it ticked
- High edition: fixed island threads sometimes reading blocks from the wrong chunk. Three of Leaf's shortcuts used a
  chunk cache that is only safe on the main thread (grass spreading and mob movement sounds could read another
  area's blocks)
- High edition: custom mob goals from plugins run with the other islands paused unless the plugin is island-safe
- `folia-supported: true` no longer makes a plugin island-safe on its own (`-Ddifflux.trustFoliaPlugins=true`
  restores it)
- `-Ddifflux.checkReach=true` logs any island code that reaches past these limits (for testing)
- Same speed as 0.1.0 (100 players in one town 14.9 vs 14.6 ms, 200 players far apart 13.6 vs 13.7 ms). With 12
  common plugins and 100 players: 22.8 ms, Paper 64.2 ms

## 0.1.0 (Leaf 26.3, Paper 26.3)

- First release
- Editions: low (one tick thread, Leaf's async helpers) and high (Difflux multicore engine), picked by core count
- Leaf options that passed the behaviour tests are on by default, the others off
- Locator Bar updated once per tick instead of on every move
- Natural spawning in busy areas searches on several cores and spawns in Paper's order
- Block face shapes built on first use
- No update check, bStats off, an empty server pauses after 60 seconds
