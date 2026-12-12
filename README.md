*World Preview* draws a map of a Minecraft world seed before the world is generated: biomes,
structures, heightmap and Y-layer intersections.

> **This is an unofficial community fork** of
> [World Preview](https://modrinth.com/mod/world-preview) by Caeruleus Draconis & Taiterio.
> The original stopped at Minecraft 1.21. This fork carries the project forward for 1.20.1 (on
> Fabric and Forge) and for 1.21.1, 1.21.11, 26.1.2, 26.2 and 26.3 (on Fabric and
> NeoForge), plus a number of extra features.
> All credit for the mod itself belongs to its authors. Licensed under Apache-2.0.

**Download** → [CurseForge](https://www.curseforge.com/minecraft/mc-mods/world-preview-unofficial-port) · [GitHub Releases](../../releases) · **Report a bug** → [Issues](../../issues)

---

## Supported versions

| Minecraft | Fabric | NeoForge / Forge | Branch |
|-----------|--------|-----------------|--------|
| `1.20.1`  | ✅ | Forge ✅ | `1.20.1` |
| `1.21.1`  | ✅ | NeoForge ✅ | `1.21.1` |
| `1.21.11` | ✅ | NeoForge ✅ | `1.21.11` |
| `26.1.2`  | ✅ | NeoForge ✅ | `26.1.2` |
| `26.2`    | ✅ | NeoForge ✅ | `26.2` |
| `26.3`    | ✅ | NeoForge ✅ | `26.3` |

This branch is the `26.2` line of the table above. Every supported version has its own
branch named after the Minecraft version; the default branch `main` only carries the
README, the CHANGELOG and the issue templates. To work on a version, check out that
version's branch, e.g. `git clone -b <minecraft version> https://github.com/seisou123/World-Preview-Unofficial-Port-.git`.

Minecraft versions other than those listed above are not covered by this fork; for older 1.20.x
and 1.21 releases outside this list, the original mod remains available.

> The original project's pages ([Modrinth](https://modrinth.com/mod/world-preview),
> [CurseForge](https://www.curseforge.com/minecraft/mc-mods/world-preview)) do not include this
> fork's builds. This fork ships on
> [CurseForge](https://www.curseforge.com/minecraft/mc-mods/world-preview-unofficial-port) and
> through [Releases](../../releases).

## Installation

1. Download the jar for your **exact** Minecraft version **and** mod loader, from
   [CurseForge](https://www.curseforge.com/minecraft/mc-mods/world-preview-unofficial-port) or
   [Releases](../../releases).
   Asset names look like `world_preview-<mod version>-<minecraft version>-<loader>.jar`; the loader
   segment is lowercase (`fabric`, `neoforge`) except on 1.20.1, where it is `Fabric` or `Forge`;
   the `.dev` and `.sources` variants are for developers and are not meant to be played.
2. Put the jar into the `mods` folder of your Minecraft instance.
3. On Fabric you also need [Fabric API](https://modrinth.com/mod/fabric-api); the build uses Fabric
   Loader 0.19.3 with a 0.19.3 runtime floor and runs on Java 25. On NeoForge the jar declares
   NeoForge 26.2.0.40-beta and nothing beyond NeoForge itself is required.

---

## What differs from the original mod

The list below records where this fork departs from the original. Anything not listed here is
unchanged from upstream behaviour.

### Changed behaviour

| | Original (≤ MC 1.21) | This fork |
|---|---|---|
| **Scroll wheel** | moves along the Y axis | zooms the map; `Ctrl`+scroll always zooms and `Alt`+scroll always moves along Y, and the bare wheel can be set back to moving along Y in `Settings → General → Scroll wheel zooms map` |
| **Zoom** | set from the config menu | a 5-step ladder (16, 8, 4, 2 or 1 pixels per chunk; 4 by default), reachable from the mouse wheel, the settings screen and a scale-bar slider at the bottom-left of the map. The two most zoomed-out steps (2 and 1 pixels per chunk) resample the map, so they take a moment |
| **Minecraft version** | 1.20.x, 1.21 | 1.20.1, 1.21.1, 1.21.11, 26.1.2, 26.2, 26.3 |
| **Mod loader** | Fabric, Forge, Quilt | Fabric, NeoForge (1.21.1 and later); Fabric, Forge (1.20.1) |
| **Settings screen** | a single screen | sidebar with separate pages, plus a *Reset to defaults* button |
| **Starting Y layer** | the build limit | about one third of the world height (≈ Y 64 in the Overworld) |
### Added in this fork

Most of the following are opt-in: each has its own button or setting, and none of them change the
preview until you turn them on; the exceptions — drag preloading, which is on by default, the
automatic backup and migration of the config files, and the mod compatibility registry, which has
no setting of its own yet — only affect sampling work and files, never what the preview shows.

**Seed search** scans random seeds against a set of criteria: up to four biomes (any of them
counts), a structure, a minimum biome area share, a maximum distance to the nearest matching biome
and a separate distance limit for the structure. Results are ranked, and a search runs in the background,
so it keeps going while you are on another screen. Only random-spread structures can be searched
for; concentric-ring ones such as strongholds are not supported yet.

The seed screen brings the seed box with Random and Save, the search criteria, and the results,
history, favourites and saved-seed lists together in one place. Matching searches are stored; a row
applies its seed on click, adds it to favourites on `Shift`+right-click, saves it to the
saved-seed list on `Ctrl`+right-click and deletes it on right-click; the history view also
has a button that clears all non-favourite entries. A **seed
comparison** screen puts the current seed next to up to seven others and reports biome diversity,
water share, the dominant biome and a spawn score.

The **world analysis engine** works on a region you select: biome distribution, height range,
mean height, slope statistics and flat-area ratio, plus a terrain cross-section, a height
histogram and a spawn quality score with reasons. The tables export as CSV and JSON into
`config/world_preview/reports/`. Structure rows in the overview are clickable to drop a
waypoint at a structure; one button adds waypoints for every structure in the analyzed region.

**Terrain map export** writes the current seed's terrain as a high-resolution PNG, with a
configurable radius and blocks-per-pixel, nine terrain classes or opt-in per-biome colors (the
preview's own biome colors, with a JSON legend next to the PNG), an optional contour overlay and
an optional coordinate grid. A grayscale heightmap PNG and per-category pixel counts in the
sidecar JSON are opt-in, and biomes are sampled at the Y layer the preview is scrolled to. It can also walk every dimension of the seed in one batch, and the
analysis screen's "Export This Region" action opens it prefilled with the analyzed area. Every
completed export is appended to a history file, and the export screen browses the full history;
clicking a row copies the exported file's absolute path. Output goes to
`config/world_preview/terrain_exports/`. The plain "save the preview as PNG" button in
the settings writes a JSON sidecar with the seed, dimension and view parameters next to the
image.

Two further opt-ins live in `Settings → General`: **Open preview at player** anchors the
preview's initial view on the player's position instead of the last position or the world
origin, and **Hover: noise values** appends the sampled temperature, humidity, continentalness,
erosion, depth, weirdness and peaks-valleys values to the map hover panel. The map also
remembers its last position between sessions.

**Waypoints** are named, coloured pins stored per seed and dimension. Switch on `Waypoints` and
left-click the map to place one; left-click a pin again to rename, recolour or delete it, and
right-click it to copy a `/tp` command to its coordinates. The
**measure tool** works with two clicks and reports the distance, the axis deltas and the surface height
difference between both endpoints; right-click
clears it. **Spawn point override** places a spawn pin during world creation and applies those
coordinates as the world's spawn point, without cheats.

For the heightmap view there is **hillshade** (simulated sun illumination, with azimuth,
altitude, ambient and exaggeration) and **contour lines** at a configurable interval. On
versions with the surface-level router (1.21.11 and the 26.x line), the biome view can be
shaded with the same hillshade through the opt-in _Terrain shading on the biome view_ setting
(with a Low/High/Ultra _Shading quality_ tier); without a sampled height layer it uses the
surface estimate. The opt-in _Terrain palette on the biome view_ setting instead paints a
height-based terrain palette — water depth, sand, grass, forest, rock and snow, with a per-pixel
dither — and samples the exact height layer so its land/water split follows real elevations. The **noise parameter views**
cover temperature, humidity, continentalness, erosion, depth, weirdness
and peaks & valleys, each with its own colour gradient and drawn as a smooth gradient.

Smaller things: a **minimap**, live statistics, coordinates, per-biome block counts,
**preloading** of the area around the viewport (optionally only when worker threads are idle) and
automatic **backup and migration** of the config files. Sampling is mod-agnostic: biomes,
structures and colour maps that world-gen mods add are picked up through the datapack mechanism.
A built-in **mod compatibility registry** (Terralith, Biomes O' Plenty, TerraFirmaCraft, Oh The
Biomes You'll Go, Astral Sorcery, Nature's Spirit, Oh The Trees, Awaken, Wither Storm Mod and
TofuCraft are pre-registered) is groundwork for dedicated per-mod generator handling and does not
change sampling yet. Sampling, export and analysis also cover **other dimensions**, including ones
with non-standard height limits.

**Performance** has had several passes over the render path, sampling and idle-frame cost. Ongoing
rather than finished.

### Taken over from the original unchanged

- The biome, heightmap and Y-intersection views, and the structure visibility toggles.
- The layer load order: biomes → structures → heightmap → intersections → adjacent Y layers.
- Click-and-drag panning, arrow-key panning, `Home` to recentre on the origin.
- Persistent seed storage, biome highlighting, the cache for in-game and world-creation
  previews (with optional compression) and the thread-count setting.
- The in-game preview from the pause menu (singleplayer only).
- The datapack mechanism for registering new biomes, structures and colour maps.

---

## Usage

> The screenshots in this section are placeholders, still to be redrawn for the current UI. The
> notes below name the file each one will use.

*World Preview* adds a `Preview` tab to the Singleplayer menu.

> `img/preview-tab.png` — the Preview tab with its sidebar (Biomes / Structures / Seeds /
> Analysis), the map, and the scale bar at the bottom-left.

Opening it samples a random seed and draws a biome map. By default the Overworld is previewed,
structures and the heightmap are off, and no noise samples are stored — all of that is
configured in `Settings` (the wrench button, top-right over the map).

### Moving on the map

- **Drag** the map to travel along X and Z. While the mouse is held, the biome layer samples one
  point per chunk and the detail layers — structures, heightmap, intersections and the adjacent
  Y layers — wait; releasing re-samples the dragged area at full resolution and queues the
  detail layers.
- **Scroll** to zoom by default. `Ctrl`+scroll always zooms, `Alt`+scroll always moves along
  the Y axis; the behaviour of the bare wheel is a setting.
- Moving along Y lets you see cave biomes. Note that non-cave biomes span the whole world
  height, so they will look the same on every layer.
- **Arrow keys** pan, **Home** recentres on (0, 0).
- The **scale bar** at the bottom-left shows the current scale and doubles as a zoom slider.

### Render modes

Switch from the toolbar in the preview:

| Mode | Shows |
|---|---|
| **Biomes** | biome colours (default) |
| **Heightmap** | colourised elevation, with selectable colour maps |
| **Y-intersections** | blocks on the current Y layer, with the layer below drawn in a lighter shade |
| **Noise parameters** | temperature, humidity, continentalness, erosion, depth, weirdness and peaks & valleys |

Structures are not a view of their own: once structure sampling is on, individual structure types
are toggled from the structures list.

> One per mode: `img/render-biomes.png`, `img/render-structures.png`, `img/render-heightmap.png`,
> `img/render-y-int.png`, `img/render-noise.png`.

### Seed tools

The `Seeds` button in the sidebar opens the seed hub: the seed box with Random and Save, the
search criteria, and the results / history / favourites / saved-seeds tabs.

> `img/seeds-hub.png` — the criteria panel on the left and the tabbed results panel on the right.

### World analysis

The `Analysis` button opens the analysis screen; it is shown by default and can be hidden in
`Settings → General → Enable analysis area`. Region coordinates define the analysed area, and the
right-hand panel switches between a terrain profile, a height chart and a biome-share
breakdown, next to a stats panel.

> `img/analysis.png` — the analysis screen with its region controls and chart tabs.

### In-game preview

For singleplayer worlds a button is added to the pause menu, so you can open the preview
without leaving the world.

> `img/ingame.png` — the preview opened from the pause menu.

---

## FAQ

**Q: Scrolling does not zoom the preview!**

**A:** Scrolling zooms by default in this fork, so if yours does not, check
`Settings → General → Scroll wheel zooms map`; when that box is off, the wheel moves along the
Y axis instead and you need `Ctrl`+scroll to zoom. `Alt`+scroll always moves along Y.
A blank Y-intersections view is a different problem; see the next entry.

**Q: The Y-intersections view is completely white / black.**

**A:** The preview starts at roughly one third of the world height (≈ Y 64 in the Overworld).
If you still see nothing, scroll to a lower Y layer — or to a higher one, in a dimension whose
terrain sits above its middle.

**Q: My CPU is at 100%!**

**A:** Lower the thread count in `Settings → General` (the setting is labelled *Number of biome
sampling threads*), and turn off *Enable drag preloading* there as well. *World Preview* computes
the biome preview, structures and heightmap as fast as it can, which is CPU-hungry by design.
Lowering *The amount of samples per chunk* on the `Resolution` page reduces the work further, at
the cost of a coarser preview.

**Q: Will older Minecraft versions be supported?**

**A:** This fork ships for 1.20.1, 1.21.1, 1.21.11, 26.1.2, 26.2 and 26.3. Other Minecraft versions
are not covered by this fork. For 1.20.x and 1.21 the original mod remains available, on Fabric,
Forge and Quilt.
**Q: Does this run on a server, or in multiplayer?**

**A:** It is client-side and singleplayer-only. Install it on the client; a server does not
need it, and the preview is not available on a server world.

**Q: Where is the config file, and what else does the mod write to disk?**

**A:** `config/world_preview/config.json`. Backups and migrations of older files happen
automatically. Terrain exports land in `config/world_preview/terrain_exports/` and analysis
reports in `config/world_preview/reports/`.

**Q: How do I add support for new biomes, structures or colour maps?**

**A:** The same way as in the original mod: through the Minecraft datapack mechanism. The
data format is unchanged by this fork.

**Q: Fabric, NeoForge or Forge? Do I need anything else?**

**A:** Pick the jar that matches both your Minecraft version and your loader. Fabric users
also need Fabric API; NeoForge and Forge users do not need anything beyond the loader itself.

---

## Mod compatibility and known issues

This mod is compatible with most mods, including those that add biomes and dimensions.
For the state of the built-in mod compatibility registry, see *Added in this fork* above.

### TerraFirmaCraft (TFC)

World Preview is compatible with TFC, with one known limitation: the Y-intersections view stays
white on every Y layer, because the column data this view samples is not exposed by
`TFCChunkGenerator`'s
[`getBaseColumn`](https://github.com/TerraFirmaCraft/TerraFirmaCraft/blob/v3.1.2-beta/src/main/java/net/dries007/tfc/world/TFCChunkGenerator.java#L643-L646).

That comes from the data TFC exposes, not from a bug in TFC.

---

## Credits and license

- The original mod, its design and the large majority of its code are by
  [Caeruleus Draconis](https://github.com/caeruleusDraconis) & [Taiterio](https://github.com/Taiterio).
  This fork only exists because of their work.
- The original project's source repository:
  [caeruleusDraconis/world-preview](https://github.com/caeruleusDraconis/world-preview).
- This fork is maintained by a single person.
- Anything the port adds, and anything it breaks, is this fork's own responsibility.
- Licensed under **Apache-2.0**; see [LICENSE](LICENSE).
- User-visible release history: [CHANGELOG.md](CHANGELOG.md).
- A per-file record of the upstream sources this fork modified ships as `CHANGES.md` in each
  version branch — for example
  [1.21.11](https://github.com/seisou123/World-Preview-Unofficial-Port-/blob/1.21.11/CHANGES.md).