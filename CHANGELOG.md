# Changelog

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
