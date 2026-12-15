# Developing Diffract

## Layout

Diffract is a paperweight fork of Leaf. The folders keep Leaf's names so Leaf updates merge with few conflicts.

| Path | Content |
|---|---|
| `gradle.properties` | MC version and the pinned Paper commit (`paperCommit`) |
| `leaf-server/minecraft-patches/features/` | patches against Minecraft sources: Leaf's up to 0314, Diffluence, Difflux and Diffract after that |
| `leaf-server/paper-patches/features/` | patches against Paper's own server sources |
| `leaf-server/src/main/java/diffract/` | editions (`Edition`) |
| `leaf-server/src/main/java/difflux/` | island scheduler (`Islands`), island threads, plugin safety, modes |
| `leaf-server/src/main/java/diffluence/` | Diffluence classes (player index, worker pool, verify helpers) |
| `leaf-server/src/main/java/org/dreeam/leaf/config/modules/` | Leaf's options; Diffract changes their defaults here |
| `benchkit/` | benchmark kit: bots, bench plugin, parity plugin, run scripts, machine profiles |

Generated, never edit by hand, not committed: `paper-api/`, `paper-server/`, `leaf-server/src/minecraft/`.

## Patch workflow (paperweight)

```bash
export JAVA_HOME=/usr/lib/jvm/java-25-openjdk
./gradlew applyAllPatches                        # regenerate sources from Paper + Leaf + our patches
# edit leaf-server/src/minecraft/java/... then commit inside that nested repo:
git -C leaf-server/src/minecraft/java commit -am "My change"
./gradlew rebuildMinecraftFeaturePatches
# Paper-layer changes: edit paper-server/..., commit inside paper-server, then
./gradlew rebuildPaperServerFeaturePatches
./gradlew createPaperclipJar                     # separate invocation, never together with applyAllPatches
```

## Rules for a change

1. **Same behaviour as Paper.** `specs/timing-parity.sh` must give Paper's file, `specs/redstone-parity.sh` (217 counters) must match Paper except loose item
   counts, `specs/farm-parity.sh` must give the mob farm Paper's spawns, and a natural world must stay within
   Paper's run-to-run range. Run Paper against Paper first to know the noise.
2. **Plugins keep working.** Anything that can reach outside its island stops the other islands first.
3. **No leaks, no errors.** Long runs without exceptions; live memory after full GCs grows like Paper's.
4. **Measured.** On the profile it is meant for (`specs/run-profile.sh low2|low4|high16`), against Leaf with
   the same JVM flags.

## Benchmark kit

```bash
cd benchkit && scripts/build.sh                       # bots and plugins against the stock Paper extraction
scripts/run-busy.sh mylabel stock                     # one busy run on stock Paper
DIFFLUENCE_JAR=../dist/diffract-26.3-0.1.10.jar scripts/run-busy.sh mylabel diffluence
scripts/campaign.sh my.spec 3                         # interleaved repeats of a spec file
python3 scripts/report.py runs/busy <campaign tag>     # tick, CPU, RSS, live heap, disk and network per run
specs/run-profile.sh low2 mycampaign my.spec 3        # same on an emulated weak 2-core machine
HDD=1 specs/run-profile.sh low2 ...                   # and a slow hard disk
specs/redstone-parity.sh rp1 stock d=../dist/diffract-26.3-0.1.10.jar
specs/timing-parity.sh t1 stock new=../dist/diffract-26.3-0.1.10.jar   # piston/TNT/falling block timing, then: diff runs/timing-t1-stock.tsv runs/timing-t1-new.tsv
specs/farm-parity.sh fp1 ../dist/diffract-26.3-0.1.10.jar 2
```

Plugin tests in `benchkit/probe` (build each folder into a jar with `javac` against the server jar, as the bench
plugin): `safe` is an island-safe plugin that fires its own event while holding a monitor, a `ReentrantLock` and a
chain of two locks; `unsafe` is a normal plugin that listens to it and to statistic changes and adds an NMS goal to
every mob; `chaos` is a normal plugin that does random world-wide actions from events and puts its code into vanilla
goals, look controls and a map renderer. Run them with `PLUGINS_DIR` on a world with far-apart bases
(`-Dbench.spread=2048`) on the high edition; the files they write (`-Dprobe.out`, `-Dchaos.out`) must show no
counter above 1 for "MaxConcurrent", and the server must not hang. `-Ddifflux.fuzz=true` adds random short waits on
the island threads; the timing and redstone tests must still match Paper with it.

Jars, extraction caches and world templates live in `$BENCH_DATA` (default `benchkit/data`, not committed). Put
the official `paper-26.3-263.jar` into `$BENCH_DATA/jars/`; `scripts/build.sh` unpacks it on the first run. Build the
busy world once with `TEMPLATE=fresh BUILD=1 KEEP_WORLD=1 scripts/run-busy.sh make-world stock` and copy the kept
`world` folder to `$BENCH_DATA/templates/busy263`. A spec file has one server per line, for example
`paper stock` and `dfr diffluence DIFFLUENCE_JAR=/path/diffract.jar -Ddiffract.edition=high`. The profiles use cpu numbers of a Ryzen 9 9950X3D
(V-cache CCD 0-7,16-23); change `SERVER_CPUS` and `BOT_CPUS` for other CPUs. See [BENCHMARKS.md](BENCHMARKS.md).
