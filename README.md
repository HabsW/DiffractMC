# Diffract

A Minecraft server that tries to be the cheapest to run. One jar, two editions: **low** for old or small
machines (2 to 4 cores, a few GB of RAM, a hard disk) and **high** for bigger ones, where far-apart areas and
crowds tick on several cores. It's a fork of [Leaf](https://github.com/Winds-Studio/Leaf) with the multicore
engine from [Difflux](https://github.com/HabsW/DiffluxMC).

- Minecraft: Java Edition 26.3
- Based on: Leaf 26.3 (Paper 26.3)
- Java: 25
- Plugins: Bukkit, Spigot and Paper plugins (it's server software, no mod loader needed)

## Download

**[Download diffract-26.3-0.1.10.jar](https://github.com/HabsW/DiffractMC/releases/download/v0.1.10/diffract-26.3-0.1.10.jar)**

Older and newer versions are on the [releases page](https://github.com/HabsW/DiffractMC/releases).

This is an early version. Back up your worlds and try it on a test copy first.

Update from any older version. Before 0.1.10 the high edition could crash when a mob walked back from the Nether
through a portal with no overworld player near it. Before 0.1.4 high-edition island code could read blocks or entities in an area
ticking on another core, and plugin code inside mob AI could run on several threads. Before 0.1.3 the high edition
could freeze with a plugin that listens to statistic changes. Before 0.1.2 the high edition ran pistons, TNT and falling blocks one tick late
compared to Paper and ignored DAB with 4 or more players; before 0.1.1 it could read blocks from the wrong chunk.

## Install

1. Stop your server and back up your worlds.
2. Replace your Paper or Leaf jar with the Diffract jar.
3. Start it like Paper, or use [start.sh](start.sh), which picks the GC flags (set `MEMORY=` for the heap):

```
java -Xms1G -Xmx2G -jar diffract-26.3-0.1.10.jar --nogui
```

Worlds, plugins and Paper configs work as they are. Diffract turns on some of Leaf's options by default. If you
come from Leaf, start once without your old `config/leaf-global.yml` to get Diffract's defaults.

Going back to Paper or Leaf: stop the server and start that jar again. Worlds, configs and plugin data are the same
format, nothing needs converting.

## Don't use this if

- You need exactly Paper's behaviour (use [Diffluence](https://github.com/HabsW/DiffluenceMC) or Paper)
- You want Leaf's options that change how the game plays (Diffract leaves those off)
- On the high edition: a plugin replaces how the world ticks through Minecraft's internals, or you use Eigencraft /
  Alternate Current redstone (that world then ticks on one thread)
- You can't keep a backup and try it on a test copy first

## Editions

The edition is picked on start: **low** on 4 or fewer CPU threads, **high** otherwise. Change it with
`edition: low` or `edition: high` in `diffract.yml`.

- **low**: one tick thread. Pathfinding, entity tracking and mob spawning use the spare cores, and the Leaf
  options that passed the tests below are on.
- **high**: far-apart areas tick on separate cores and a big crowd is split into smaller areas.

Both editions build block shapes only when they're first used (less memory) and update the Locator Bar once
per tick instead of on every player move.

What each edition changes: [docs/EDITIONS.md](docs/EDITIONS.md).

## Performance

Same PC (Ryzen 9 9950X3D, CachyOS), bots as players, all servers at 20 TPS unless noted, mean tick time
(lower is better):

| | Paper | Leaf | Leaf, all options | Folia | Diffract |
|---|---|---|---|---|---|
| 2 weak cores, 10 players | 22.2 ms | 18.1 ms | 14.3 ms | | **15.7 ms** (low) |
| 4 weak cores, 20 players | 38.4 ms | 32.2 ms | 22.1 ms | | **24.7 ms** (low) |
| 16 threads, 100 players in one town | 73.4 ms (13.7 TPS) | 56.0 ms (17.8 TPS) | 34.8 ms | 61.5 ms * | **18.5 ms** (high) |
| 16 threads, 200 players far apart | 120.6 ms (8.3 TPS) | 84.2 ms (11.9 TPS) | 44.2 ms | 4.2 ms * | **17.5 ms** (high) |

- Live heap on 2 weak cores: Paper 581 MB, Leaf 554 MB, Diffract 482 MB.
- "Leaf, all options" turns on options that change how the game behaves. Leaf with only the options Diffract
  uses: 15.6 and 25.6 ms on the weak CPUs.
- \* Folia: tick time of one region. Folia ticks every region on its own, so far-apart players get very short
  ticks there. It used 2.08 cores for that, Diffract 1.72.

Latest session (Diffract 0.1.7, 2026-12-03, 2 runs each, 6 GB heap, 2 GB on 2 cores):

| | Paper | Leaf | Diffract |
|---|---|---|---|
| 16 threads, 100 players in one town | 61.9 ms (16.1 TPS) | 47.3 ms | **15.3 ms** (high) |
| Same with 40 plugins | 111.1 ms (9.0 TPS) | | **44.6 ms** (high) |
| 2 weak cores, 10 players | 21.7 ms | 17.4 ms | **15.1 ms** (low) |

The 40-plugin row uses the shared plugin lock, the default since 0.1.8 (without it 45.4 ms).

The high-edition rows of the first table were measured on 2026-11-30 while other programs were running; on an idle desktop the same
tests gave 14.6 and 13.7 ms. Numbers here and in the Difflux README come from different sessions, heap sizes and run
lengths, so don't compare them with each other.

The weak CPU is emulated: 2 or 4 cores without V-cache with a memory-heavy load on their other SMT threads, a
memory limit for the whole server process and the same JVM flags for every server. Method and all numbers:
[docs/BENCHMARKS.md](docs/BENCHMARKS.md).

## Is it still vanilla?

Both editions were checked against Paper: piston, TNT, falling block and dispenser timing tick by tick (11,590
lines, all equal), redstone, hopper and water counts (217 counters, only loose items differ), a mob farm and a
natural world (spawns, despawns, crop growth, item moves). Apart from DAB below, Leaf options that changed
anything stayed off, for example sleeping block entities (hoppers moved 4.6 times as many items) and spawn
throttling (far fewer axolotls).

Differences from Paper you can notice:

- Mobs far from players run their AI less often (Leaf's DAB, from 12 blocks on; villagers, allays, iron golems,
  bosses and a few more are exempt). `dab.enabled: false` under `performance` in `config/leaf-global.yml` turns it
  off.
- An empty server pauses after 60 seconds, like vanilla (Paper never pauses).
- Locator Bar arrows can update one tick later.
- Glow squids dry out a little more often (Leaf does the same).
- High edition: things happening at far-apart places in the same tick can happen in a different order. Details in [docs/EDITIONS.md](docs/EDITIONS.md).
- Leaf's own changes, see [Leaf's docs](https://www.leafmc.one/docs/getting-started).

## Diffract, Difflux or Diffluence?

**Diffract** (this one)
- Aimed at low running cost: less memory than Leaf on small machines, multicore on big ones
- Built on Leaf, so more changes compared to Paper (mob AI far from players, Leaf's tweaks)

**[Difflux](https://github.com/HabsW/DiffluxMC)**
- Paper plus the multicore engine, closer to Paper
- Modes (normal, balanced, performance) if you want to trade some vanilla behaviour for speed

**[Diffluence](https://github.com/HabsW/DiffluenceMC)**
- Behaves exactly like Paper, checked at run time
- About 15-25% shorter ticks on busy servers

## Settings

Most settings are Leaf's, in `config/leaf-global.yml`. Diffract adds a few JVM flags, all optional:

| Flag | Default | |
|---|---|---|
| `-Ddiffract.edition=low` | auto | edition (or set it in `diffract.yml`) |
| `-Ddifflux.islands=false` | on in high | turn multicore ticking off |
| `-Ddifflux.islandThreads=N` | CPU cores - 1, max 15 | island threads besides the main thread |
| `-Ddifflux.helperThreads=N` | same as island threads | threads that split crowds |
| `-Ddifflux.islandSafePlugins=A,B` | | plugins whose listeners may run in parallel |
| `-Ddifflux.trustFoliaPlugins=true` | off | plugins with `folia-supported: true` count as island-safe |
| `-Ddifflux.islandSafeListeners=Plugin:Event` | | trust one plugin's listeners for one event |
| `-Ddifflux.pluginLock=false` | on | high edition: plugin listeners pause the world instead of sharing one lock |
| `-Ddiffract.deferWaypoints=false` | on | Locator Bar updated on every move, like Paper |

Plugins marked `difflux-island-safe: true` run their listeners in parallel in the high edition. All other
plugins, and custom mob goals from plugins, run one call at a time under a shared lock and pause the other areas
when they reach past their own, so they see the world like on Paper. `folia-supported: true`
alone doesn't count, because such a plugin finds no Folia classes and may use code written for one thread
(`-Ddifflux.trustFoliaPlugins=true` changes that). Not supported on the high edition: plugins that inject their
own tick loops into Minecraft's internals (NMS). Custom entities, goals, brain behaviours, mob controls and map
renderers from plugins are fine: they run with the other areas paused or on the main thread (a plugin that adds
such code to every mob makes the high edition tick on one thread for 10 minutes at a time). `/difflux` shows which
plugins and events paused the world most.

Tested on both editions with LuckPerms, EssentialsX, WorldEdit, WorldGuard, CoreProtect, ViaVersion, Chunky,
PlaceholderAPI, Multiverse, GriefPrevention, DecentHolograms and TAB: same errors and warnings as on Paper. With
these 12 plugins and 100 players the high edition ran 22.8 ms per tick, Paper 64.2 ms (15.6 TPS).

## Building

Needs JDK 25 and git.

```
./build.sh
```

The jar ends up in `dist/`. The module folders keep Leaf's names (`leaf-server`, `leaf-api`) so Leaf updates
merge easily. Patch workflow and the benchmark kit: [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md).

## What to test next

- Real old hardware instead of the emulated weak CPU and slow disk
- Real players and long uptimes (the longest test so far was 2 hours with 40 plugins)
- Idle CPU: Folia uses less while nobody is online
- Big plugin setups on real servers on the high edition

## License

GPL-3.0 for the jar. Leaf's and Paper's patches keep their licences and authors, see [LICENSE.md](LICENSE.md)
and [NOTICE](NOTICE). Not affiliated with Leaf or PaperMC, so please report problems here and not to them.

Parts of the code were written with help from AI tools.
