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

**[Download diffract-26.3-0.1.1.jar](https://github.com/HabsW/DiffractMC/releases/download/v0.1.1/diffract-26.3-0.1.1.jar)**

Older and newer versions are on the [releases page](https://github.com/HabsW/DiffractMC/releases).

Back up your worlds and try it on a test copy first.

## Install

1. Stop your server and back up your worlds.
2. Replace your Paper or Leaf jar with the Diffract jar.
3. Start it like Paper, or use [start.sh](start.sh), which picks the memory settings for you:

```
java -Xms1G -Xmx2G -jar diffract-26.3-0.1.1.jar --nogui
```

Worlds, plugins and Paper configs work as they are. Diffract turns on some of Leaf's options by default. If you
come from Leaf, start once without your old `config/leaf-global.yml` to get Diffract's defaults.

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

The weak CPU is emulated: 2 or 4 cores without V-cache with a memory-heavy load on their other SMT threads, a
memory limit for the whole server process and the same JVM flags for every server. Method and all numbers:
[docs/BENCHMARKS.md](docs/BENCHMARKS.md).

## Is it still vanilla?

Diffract's defaults and every Leaf option it turns on were checked against Paper: redstone, hoppers, pistons and water
in an exact test (217 counters), a mob-farm test and a natural world (spawns, despawns, crop growth, item
moves). Options that changed anything stayed off, for example Leaf's sleeping block entities (hoppers moved
4.6 times as many items) and spawn throttling (far fewer axolotls).

Differences from Paper you can notice:

- Mobs far from players run their AI less often (Leaf's DAB). `dab.enabled: false` under `performance` in
  `config/leaf-global.yml` turns it off.
- An empty server pauses after 60 seconds, like vanilla (Paper never pauses).
- Locator Bar arrows can update one tick later.
- High edition: things happening at far-apart places in the same tick can happen in a different order, and
  mobs spawned during a tick start ticking the next tick. Details in [docs/EDITIONS.md](docs/EDITIONS.md).
- Leaf's own changes, see [Leaf's docs](https://www.leafmc.one/docs/getting-started).

## Diffract, Difflux or Diffluence?

**Diffract** (this one)
- Cheapest to run: less memory than Leaf on small machines, multicore on big ones
- Built on Leaf, so more changes compared to Paper (mob AI far from players, Leaf's tweaks)

**[Difflux](https://github.com/HabsW/DiffluxMC)**
- Paper plus the multicore engine, closer to Paper
- Modes (normal, balanced, performance) if you want to trade some vanilla behaviour for speed

**[Diffluence](https://github.com/HabsW/DiffluenceMC)**
- Behaves exactly like Paper, checked at run time
- About 20-25% shorter ticks on busy servers

## Settings

Most settings are Leaf's, in `config/leaf-global.yml`. Diffract adds a few JVM flags, all optional:

| Flag | Default | |
|---|---|---|
| `-Ddiffract.edition=low` | auto | edition (or set it in `diffract.yml`) |
| `-Ddifflux.islands=false` | on in high | turn multicore ticking off |
| `-Ddifflux.islandThreads=N` | cores/2 - 1, max 15 | island threads besides the main thread |
| `-Ddifflux.helperThreads=N` | same as island threads | threads that split crowds |
| `-Ddifflux.islandSafePlugins=A,B` | | plugins whose listeners may run in parallel |
| `-Ddifflux.trustFoliaPlugins=true` | off | plugins with `folia-supported: true` count as island-safe |
| `-Ddiffract.deferWaypoints=false` | on | Locator Bar updated on every move, like Paper |

Plugins marked `difflux-island-safe: true` run their listeners in parallel in the high edition. All other
plugins, and custom mob goals from plugins, run with the other areas paused, like on Paper. `folia-supported: true`
alone doesn't count, because such a plugin finds no Folia classes and may use code written for one thread
(`-Ddifflux.trustFoliaPlugins=true` changes that). Not supported on the high edition: plugins that inject their
own ticking or mob AI into Minecraft's internals (NMS).

Tested on both editions with LuckPerms, EssentialsX, WorldEdit, WorldGuard, CoreProtect, ViaVersion, Chunky,
PlaceholderAPI, Multiverse, GriefPrevention, DecentHolograms and TAB: same errors and warnings as on Paper. With
these 12 plugins and 100 players the high edition ran 22.8 ms per tick, Paper 64.2 ms (15.6 TPS).

## Building

Needs JDK 25 and git.

```
./build.sh 0.1.1
```

The jar ends up in `dist/`. The module folders keep Leaf's names (`leaf-server`, `leaf-api`) so Leaf updates
merge easily. Patch workflow and the benchmark kit: [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md).

## What to test next

- Real old hardware instead of the emulated weak CPU and slow disk
- Real players and long uptimes (the longest test so far was 30 minutes)
- Idle CPU: Folia uses less while nobody is online
- Big plugin setups on real servers on the high edition
- Glow squids dry out a little more often than on Paper (Leaf does the same)

## License

GPL-3.0 for the jar. Leaf's and Paper's patches keep their licences and authors, see [LICENSE.md](LICENSE.md)
and [NOTICE](NOTICE). Not affiliated with Leaf or PaperMC, so please report problems here and not to them.

Parts of the code were written with help from AI tools.
