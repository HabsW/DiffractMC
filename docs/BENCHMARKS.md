# Diffract benchmarks

All numbers come from one PC, measured on 2026-11-30 unless a section says otherwise. Don't compare them with numbers
from other machines or from the Difflux docs (other sessions, heap sizes and run lengths).

## Method

- Real players: bots connect over TCP and move with normal physics, so the server checks them like real clients.
  A Paper plugin records the server's own tick time.
- Every configuration in a test ran interleaved with the others (A, B, C, A, B, C), with the same JVM flags.
- Warmup after all players joined, then 1,200 measured ticks (low2, low4: 600 warmup ticks; crowd, spread: 1,200).
- Host: Ryzen 9 9950X3D (16 cores, 32 threads), 32 GB, CachyOS, OpenJDK 25.
- Jars: Paper 26.3-263, Leaf 26.3 (build 39, and the same Leaf source Diffract is built on for the weak-CPU
  tests), Folia 26.3-30, Canvas 26.3-1048, Diffract 0.1.0 (build dev19).

### Weak CPU (low2, low4)

- The server gets 2 or 4 cores of the CCD without V-cache. A memory-heavy load (`dd` plus a busy loop) runs on
  their SMT siblings, so each core is about 4.7 times slower than a V-cache core in Minecraft.
- Memory limit for the whole server process: 2 GB (low2) or 4 GB (low4). Heap 1,200 MB or 2,500 MB.
- JVM flags for every server: ParallelGC, compact object headers, `-Xms128M`.
- low2: 10 players (5 walking around a town with farms and redstone, 2 AFK at farms, 2 exploring new chunks,
  1 at an outlying base). low4: 20 players in the same mix.
- The bots run on the other CCD.

### Many cores (high16)

- The server gets the V-cache CCD (8 cores, 16 threads), 6 GB heap, Aikar's G1 flags. Bots on the other CCD.
- crowd: 100 players, 40 in one town (trading hall, iron and mob farms, animal pens, hopper storage, redstone),
  15 AFK at farms, 20 at outlying bases, 25 exploring.
- spread: 200 players in 20 groups of 10, each group at its own base, 2,048 blocks apart. Far enough that Folia
  and Canvas give every group its own region.
- Folia and Canvas run with 12 tick threads.
- The desktop was in use during the high16 tests (other programs used about 1.5 to 3.5 cores of the same CCD).
  This hit every server in the test the same way, but the numbers are higher than on an idle machine. On a quiet
  machine right after, the spread test gave Diffract 13.7 ms (2 runs).

### Leaf configurations

- **Leaf**: Leaf as shipped.
- **Leaf, same options**: Leaf with the options Diffract's low edition turns on, nothing else.
- **Leaf, all options**: every Leaf performance option on, including the ones Diffract leaves off because they
  changed redstone, hoppers or spawning in our tests (sleeping block entities, spawn throttling and others).

## Results

Mean tick time in ms (lower is better), the range over the runs, and the process CPU use. "heap" is the live heap
after full GCs, averaged over the measured part.

### low2: 2 weak cores, 10 players (3 runs each)

| | mean tick | p99 | CPU cores | heap MB | RSS MB |
|---|---|---|---|---|---|
| Paper | 22.2 (21.7-22.6) | 39.0 | 0.58 | 581 | 1,214 |
| Leaf | 18.1 (18.0-18.3) | 34.0 | 0.52 | 554 | 1,268 |
| Leaf, same options | 15.6 (15.3-15.8) | 30.5 | 0.49 | 542 | 1,273 |
| Leaf, all options | 14.3 (13.9-14.5) | 29.0 | 0.46 | 545 | 1,282 |
| **Diffract low** | **15.7 (15.6-15.9)** | **31.1** | **0.48** | **482** | **1,176** |

### low4: 4 weak cores, 20 players (2 runs each)

| | mean tick | p99 | CPU cores | heap MB | RSS MB |
|---|---|---|---|---|---|
| Paper | 38.4 (37.6-39.2) | 51.8 | 0.98 | 696 | 1,758 |
| Leaf | 32.2 (30.1-34.3) | 43.8 | 0.94 | 705 | 1,885 |
| Leaf, same options | 25.6 (24.7-26.5) | 35.8 | 0.85 | 678 | 1,940 |
| Leaf, all options | 22.1 (21.3-23.0) | 29.9 | 0.76 | 686 | 1,946 |
| **Diffract low** | **24.7 (24.2-25.2)** | **34.8** | **0.80** | **615** | **1,809** |

### low2 on a slow hard disk (2 runs each, older build dev15)

The server's disk limited to 120 IOPS and 110 MB/s, otherwise like low2.

| | mean tick | p99 | heap MB |
|---|---|---|---|
| Paper | 23.8 | 46.6 | 720 |
| Leaf | 19.6 | 37.4 | 702 |
| **Diffract low** | **16.3** | **34.1** | **626** |

### crowd: 100 players, 16 threads (2 runs each)

| | mean tick | TPS | p99 | CPU cores |
|---|---|---|---|---|
| Paper | 73.4 | 13.7 | 88.3 | 1.45 |
| Leaf | 56.0 | 17.8 | 70.1 | 1.54 |
| Leaf, all options | 34.8 | 20 | 46.2 | 1.34 |
| Folia (12 threads) | 61.5 * | | 84.9 * | 1.33 |
| Canvas (12 threads) | 71.1 * | | 75.6 * | 1.45 |
| **Diffract high** | **18.5** | **20** | **28.4** | **1.75** |

### spread: 200 players in 20 far-apart groups, 16 threads (2 runs each)

| | mean tick | TPS | p99 | CPU cores |
|---|---|---|---|---|
| Paper | 120.6 | 8.3 | 149.0 | 1.52 |
| Leaf | 84.2 | 11.9 | 106.1 | 1.62 |
| Leaf, all options | 44.2 | 20 | 58.2 | 1.82 |
| Folia (12 threads) | 4.2 * | | 8.1 * | 2.08 |
| Canvas (12 threads) | 4.8 * | | 6.3 * | 2.63 |
| **Diffract high** | **17.5** | **20** | **22.4** | **1.72** |

\* Folia and Canvas: tick time of one region. Their regions tick on their own, so a 61 ms region in the crowd
test runs at about 16 TPS while the rest of the world runs at 20. Diffract and the others tick the whole server
at once, so their number is the whole tick.

### 0.1.10 checks (2026-12-15)

- Portal crash: zombies sent from the Nether to a portal with no player near. 0.1.9 (high edition) crashed within a
  second in 2 of 2 runs; 0.1.10 took 6710 trips on high and 2370 on low (one way and both ways) without a crash or warning
- High edition, tick-by-tick timing against Paper, 11,590 lines: all equal
- High edition, redstone and hopper counters against Paper: equal, except the number of items lying around, which is
  random in Paper too
- 100 players, 2 alternating runs each on 8 threads with other programs running: 0.1.9 24.2 ms, 0.1.10 24.0 ms (same)

### 0.1.9 checks (1 run each, 2026-12-03)

High edition: tick-by-tick timing against Paper, 11,590 lines, all equal. Lock probes and the chaos plugin with
`-Ddifflux.autoFallback=false` (so they stay multicore): no errors, plugin goals never on two threads at once, no
handoffs or stuck pauses.

### 0.1.7 (same session, 2 runs each, 2026-12-03)

Paper 26.3 build 273, Leaf 26.3, Diffract 0.1.7, 6 GB heap (2 GB on low2), 1,200 warmup and 2,400 measured ticks.

| | Paper | Leaf | Diffract | Diffract, plugin lock on |
|---|---|---|---|---|
| crowd (high) | 61.9 ms, p99 75.8 | 47.3 ms, p99 59.2 | 15.3 ms, p99 22.5 | |
| crowd with the 40 plugins below (high) | 111.1 ms, p99 128.9 | | 45.4 ms, p99 57.5 | 44.6 ms, p99 55.7 |
| low2 (low) | 21.7 ms, p99 34.9 | 17.4 ms, p99 32.5 | 15.1 ms, p99 28.5 | |

Live heap on low2: Paper 581 MB, Leaf 552 MB, Diffract 478 MB. With the 40 plugins, ticks over 50 ms: Paper 2,400 of
2,400, Diffract 166, with the plugin lock 123. The plugin lock is the default since 0.1.8. The only errors in the logs
were Skript's update check (GitHub answered 403), on Paper too.

2 hours of crowd with the 40 plugins and the plugin lock (0.1.7, high): 43.0 ms mean, p99 52.2 ms, 20.0 TPS, no errors
besides plugin update checks. Heap after young GC 2.88 GB at 10-20 minutes, 2.94 GB in the last 10 minutes, no full GC.

spread (200 players) ran out of memory at 6 GB on every server (Paper, Leaf, Difflux, Diffract), so it isn't in this
session.

### crowd with 12 plugins (0.1.1, 2 runs each, 2026-12-01)

The crowd test with LuckPerms, EssentialsX, WorldEdit, WorldGuard, CoreProtect, ViaVersion, Chunky,
PlaceholderAPI, Multiverse-Core, GriefPrevention, DecentHolograms and TAB installed, default configs, 2,400
measured ticks. None of these plugins is island-safe, so every event they listen to pauses the other islands
(about 2,000 times per tick). The desktop was idle in this session.

| | mean tick | TPS | p99 | CPU cores |
|---|---|---|---|---|
| Paper | 64.2 | 15.6 | 79.2 | 1.55 |
| **Diffract high** | **22.8** | **20** | **30.4** | **1.73** |

### 0.1.4 vs 0.1.3 (same session, 1 run each, 2026-12-02)

crowd: 0.1.3 15.2 ms, 0.1.4 15.4 ms.

### 0.1.3 vs 0.1.2 (same session, 2 runs each, 2026-12-01)

| | 0.1.2 | 0.1.3 |
|---|---|---|
| crowd | 16.1 (16.0-16.3) | 16.6 (15.8-17.3) |
| spread | 15.2 (14.4-16.0) | 15.0 (14.3-15.7) |
| low2 | 16.6 (16.5-16.6) | 16.4 (16.2-16.5) |

### crowd with 40 plugins (0.1.3, 2 runs each, 2026-12-01)

The 12 plugins above plus BlueMap, DiscordSRV, Geyser, Skript, FancyNpcs, FancyHolograms, SkinsRestorer, Simple
Voice Chat, Multiverse-Inventories, ViaBackwards, ViaRewind, PacketEvents, LifeStealZ, VeinMiner, InvSee++, TabTPS
and 12 smaller ones. 2,400 measured ticks.

| | mean tick | TPS | p99 | CPU cores |
|---|---|---|---|---|
| Paper 26.3-273 | 120.5 | 8.3 | 140.9 | 1.58 |
| **Diffract high** | **47.2** | **19.9** | **63.6** | **3.00** |

All 40 loaded and logged the same errors as on Paper (2 lines about missing config). WorldGuard and
Multiverse-Core caused almost all pauses (about 2,000 each per tick). 0.1.2 ran the same set at 49.7 ms (1 run).

30 minutes of crowd on 0.1.3 (high): no errors, 14.3 ms, live memory 2.1 GB after the first minutes and 2.2 GB at the
end.

### 0.1.2 vs 0.1.1 (same session, idle desktop; spread 3 runs each, the others 2)

| | 0.1.1 | 0.1.2 |
|---|---|---|
| crowd | 15.2 (15.1-15.3) | 15.8 (15.3-16.3) |
| spread | 13.9 (13.7-14.1) | 13.9 (13.7-14.2) |
| low2 | 15.2 | 15.3 |

Crowd with the 12 plugins: 0.1.2 22.9 ms, Paper 65.7 ms. 30 minutes of crowd: no errors, live memory 2.2 to 2.3 GB.

### 0.1.1 vs 0.1.0 (2 runs each, same session, idle desktop)

| | 0.1.0 | 0.1.1 |
|---|---|---|
| crowd | 14.6 | 14.9 |
| spread | 13.7 | 13.6 |

## What this means

- Weak machines: Diffract low ticks as fast as Leaf with the same options and uses 9 to 11% less heap. Ticks are
  29 to 36% shorter than Paper's. Leaf with all options is 9 to 11% faster, but those options change how the game
  behaves.
- Crowds: Diffract high is the only server that splits one busy area over several cores. Folia and Canvas keep a
  crowd in one region on one thread.
- Far-apart players: Folia and Canvas give each group its own region, which gives each region a short tick.
  Diffract ticks all groups in parallel but waits for the slowest one, and it uses less CPU (1.72 cores vs 2.08
  and 2.63).

## Behaviour tests

- Timing (0.1.2): pistons, sticky pistons with 1 to 5 tick pulses, observers, TNT, falling sand and dispensers at five
  sites, written down every tick for 120 ticks: 11,590 lines, both editions equal to Paper. The high edition of 0.1.1
  and older differs in 2,320 of them (one tick late). 0.1.3: both editions still equal.
- Plugins that are not island-safe (0.1.3, high edition): 100 players, one island-safe plugin that fires its own event
  while holding a lock, one normal plugin that listens to it and to statistic changes and adds an NMS goal to every
  mob. 86,886 events and 742 statistic events in 1,800 ticks, the plugin's goal never ran on two threads at once, no
  hang. 0.1.2 froze on the same test.
- Locks across pauses (0.1.4, high edition, bases 2,048 blocks apart): the island-safe plugin also fires its event
  while holding a `ReentrantLock` and a chain of two locks. About 195,000 events per run, about 2,000 found the lock
  taken by another island, no hang, also with `-Ddifflux.fuzz=true`.
- Chaos plugin (0.1.4, high edition, crowd, also with fuzz): random far teleports, block changes, spawns, explosions
  and far targets from events, plus plugin code in vanilla goals, look controls and a map renderer. No errors, every
  part of the plugin ran on one thread at a time. Timing with fuzz: equal to Paper.
- Redstone: hoppers, pistons, observers, water and redstone at six sites, 2,822 ticks, 217 counters vs Paper. Both
  editions: only the number of loose items differs, which also differs between two Paper runs.
- Mob farm on a superflat world, 4,800 ticks: Diffract high 236, low 240 mobs from the farm, Paper 222-244. 0.1.3
  high, 4 runs: 204-241, Paper 206-244 in the same session.
- Natural world, 10 players, 3,600 ticks, 3 runs per edition: every counter with 100 or more events (spawns and
  despawns per mob type, crop growth, chunk loads, hopper moves) within 15% of Paper's range over six runs.
- Memory: live heap after full GCs while players explore new chunks for 9 minutes: Diffract high +92 MB, Paper
  +108 MB.
- Reach (0.1.1, `-Ddifflux.checkReach=true`): crowd, spread, players on bases only 256 blocks apart, the natural
  world, the 12 plugins, the redstone test and the mob farm. No access past the limits and no errors. The same
  check on the first 0.1.1 build found island threads reading other chunks through a chunk cache from Leaf that is
  only safe on the main thread; fixed before release. Redstone: only loose items differ from Paper; mob farm 230
  natural spawns, Paper 228 in the same session. 0.1.3: the same set with nothing past the limits, no write that
  needed a pause, no errors.
- Soak: 30 minutes with 100 players (high) and 10 players on 2 weak cores (low), no errors. Live heap of the high
  edition after the first minutes: 2,053 MB, after 30 minutes 2,258 MB.

## Plugins

LuckPerms 5.5.71, EssentialsX 2.22.0, WorldEdit 7.4.6, WorldGuard 7.0.21, CoreProtect 24.1, ViaVersion 5.12.4,
Chunky 1.5.66, PlaceholderAPI 2.12.3, Multiverse-Core 5.8.2, GriefPrevention 16.18.8, DecentHolograms 2.10.2 and
TAB 6.2.1 on Paper, Diffract low and Diffract high, with 10 players online. Each server ran the same console
commands (permissions, regions, CoreProtect, a Chunky task, a new Multiverse world, holograms). All plugins
loaded on all three, and Diffract logged no error or exception that Paper didn't log too.

## Reproduce

The benchmark kit is in [benchkit/](../benchkit). See [DEVELOPMENT.md](DEVELOPMENT.md) for the commands.
