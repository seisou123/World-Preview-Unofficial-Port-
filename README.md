*World Preview* draws a map of a Minecraft world seed before the world is generated: biomes,
structures, heightmap and Y-layer intersections.

> **This is an unofficial community fork** of
> [World Preview](https://modrinth.com/mod/world-preview) by Caeruleus Draconis & Taiterio.
> The original stopped at Minecraft 1.21. This fork carries the project forward for 1.20.1 (on
> Fabric and Forge), for 1.21.1, 1.21.11, 26.1.2, 26.2 and 26.3 (on Fabric and
> NeoForge), and for 26.4 and 26.4.1 (Fabric; NeoForge on 26.4.1), plus a number of extra
> features.
> All credit for the mod itself belongs to its authors. Licensed under Apache-2.0.

**Download** → [CurseForge](https://www.curseforge.com/minecraft/mc-mods/world-preview-unofficial-port) · [Modrinth](https://modrinth.com/mod/world-preview-fork) · [GitHub Releases](../../releases) · **Report a bug** → [Issues](../../issues)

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
| `26.4`    | ✅ | — | `26.4.1` |
| `26.4.1`  | ✅ | NeoForge ✅ | `26.4.1` |

This branch is the `26.4.1` line of the table above. Branches are named after their
primary Minecraft version (the `26.4` line shares the `26.4.1` branch); the default branch
`main` only carries the README, the CHANGELOG and the issue templates. To work on a
version, check out its branch, e.g. `git clone -b 26.4.1 https://github.com/seisou123/World-Preview-Unofficial-Port-.git`.

Minecraft versions other than those listed above are not covered by this fork; for older 1.20.x
and 1.21 releases outside this list, the original mod remains available.

> The original project's pages ([Modrinth](https://modrinth.com/mod/world-preview),
> [CurseForge](https://www.curseforge.com/minecraft/mc-mods/world-preview)) do not include this
> fork's builds. This fork ships on
> [CurseForge](https://www.curseforge.com/minecraft/mc-mods/world-preview-unofficial-port),
> [Modrinth](https://modrinth.com/mod/world-preview-fork) and
> through [GitHub Releases](../../releases).

## Installation

1. Download the file for your **Minecraft version** and **mod loader** from
   [CurseForge](https://www.curseforge.com/minecraft/mc-mods/world-preview-unofficial-port),
   [Modrinth](https://modrinth.com/mod/world-preview-fork) or
   [GitHub Releases](../../releases). GitHub asset names use
   `world_preview-<mod version>-<minecraft version>-<Loader>.jar` (`Loader` is `Fabric`,
   `Forge` or `NeoForge`); the shared 26.4/26.4.1 Fabric JAR uses `26.4-26.4.1` as its
   version segment. The `-dev` and `-sources` variants are for developers and are not
   meant to be played.
2. Put the `.jar` into the `mods` folder of your Minecraft instance.
3. On Fabric, install [Fabric API](https://modrinth.com/mod/fabric-api) for your exact
   Minecraft version. The build uses Fabric Loader 0.20.1 with a 0.20.1 runtime floor and
   runs on Java 25. For NeoForge, install Minecraft 26.4.1 with NeoForge 26.4.1.3-beta;
   nothing beyond NeoForge itself is required there.

---

## What differs from the original mod

The list below records where this fork departs from the original. Anything not listed here is
unchanged from upstream behaviour.

### Changed behaviour

| | Original (≤ MC 1.21) | This fork |
|---|---|---|
| **Scroll wheel** | moves along the Y axis | zooms the map; `Ctrl`+scroll always zooms and `Alt`+scroll always moves along Y, and the bare wheel can be set back to moving along Y in `Settings → General → Scroll wheel zooms map` |
| **Zoom** | set from the config menu | a 5-step ladder (16, 8, 4, 2 or 1 pixels per chunk; 4 by default), reachable from the mouse wheel, the settings screen and a scale-bar slider at the bottom-left of the map. The two most zoomed-out steps (2 and 1 pixels per chunk) resample the map, so they take a moment |
| **Minecraft version** | 1.20.x, 1.21 | 1.20.1, 1.21.1, 1.21.11, 26.1.2, 26.2, 26.3, 26.4, 26.4.1 |
| **Mod loader** | Fabric, Forge, Quilt | Fabric, Forge and NeoForge as listed in the table above |
| **Settings screen** | a single screen | sidebar with separate pages, plus a *Reset to defaults* button |
| **Starting Y layer** | the build limit | about one third of the world height (≈ Y 64 in the Overworld) |
### Added in this fork

Most of the following are opt-in, with their own buttons or settings. Drag preloading,
surface-estimate prefill and GPU acceleration are on by default; the prefill changes
intermediate height displays while the exact scan runs. Config backup and migration are
automatic, and the mod compatibility registry has no setting of its own yet.

**Seed search** scans random seeds against a set of criteria: up to four biomes (any of them
counts), a structure, a minimum biome area share, a maximum distance to the nearest matching biome
and a separate distance limit for the structure. Results are ranked, and a search runs in the background,
so it keeps going while you are on another screen. Only random-spread structures can be searched
for; concentric-ring ones such as strongholds are not supported yet. The structure picker
shows the support level for the active structure sets. Seed search refuses unsupported
placements and asks before searching with partial or unknown support. A structure can
still appear on the preview map even if the seed search cannot check it.

The seed screen brings the seed box with Random and Save, the search criteria, and the results,
history, favourites and saved-seed lists together in one place. Matching searches are stored; a row
applies its seed on click, adds it to favourites on `Shift`+right-click, saves it to the
saved-seed list on `Ctrl`+right-click and deletes it on right-click; the history view also
has a button that clears all non-favourite entries. **Seed comparison** lets you choose up to
eight seeds from the current results, the preview, saved seeds, history and favourites, or
enter seeds by hand. It reports biome diversity, water share, the dominant biome and a
rough score based on water share, not a check of the actual spawn point.

The **world analysis engine** works on a region you select: biome distribution, height range,
mean height, slope statistics and flat-area ratio, plus a terrain cross-section, a height
histogram and a spawn quality score with reasons. The tables export as CSV and JSON into
`config/world_preview/reports/`. Click a structure in the overview or a sampled point on the
terrain profile to locate it on the map. Saving a profile point as a waypoint is a separate
action. You can also save the structures listed in the overview as waypoints.

**Terrain map export** writes the current seed's terrain as a high-resolution PNG, with a
configurable radius and blocks-per-pixel, nine terrain classes or opt-in per-biome colors (the
preview's own biome colors, with a JSON legend next to the PNG), an optional contour overlay and
an optional coordinate grid. A grayscale heightmap PNG and per-category pixel counts in the
sidecar JSON are opt-in, and biomes are sampled at the Y layer the preview is scrolled to. It can also walk every dimension of the seed in one batch, and the
analysis screen's "Export This Region" action opens it prefilled with the analyzed area. Every
completed export is appended to a history file, and the export screen browses the full history;
clicking a row copies the exported file's absolute path. Output goes to
`config/world_preview/terrain_exports/`. The plain "save the preview as PNG" button in
`Settings → Cache & Export` writes a JSON sidecar with the seed, dimension and view parameters next to the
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

**Provisional surface estimates** are available on all supported versions, including
1.20.1 and 1.21.1. In `Settings → Heightmap`, _Prefill surface estimate_
(`surfaceEstimateFill`, on by default) fills the heightmap and noise-view terrain overlay
while the exact height scan runs; exact heights replace the estimates as they arrive.
_Surface estimate on the biome view_ (`surfaceEstimateBiomeView`, off by default) also
provides approximate hover, measure and coordinate heights without an exact height layer;
it requires prefill, and those readings remain approximate until exact heights are sampled.
The estimate can run on the CPU when GPU sampling is off or unavailable. This does not add
the biome-view terrain shading or terrain palette to 1.20.1/1.21.1.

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

### GPU acceleration

`Settings → Sampling & Performance → GPU acceleration` (`gpuAcceleration`) is on by default. The nonblank
JVM system property `-Dworldpreview.gpuHeightScan=true` or `false` takes precedence over the
setting in either direction; `false` keeps sampling on the CPU.

- **1.20.1, 1.21.1, 1.21.11 and 26.1.2:** OpenGL compute for exact height scans and surface
  estimates, using the game's OpenGL/GLFW libraries without adding a library to the mod jar.
  It requires OpenGL 4.3 and 64-bit shader floats and uses a separate hidden context. This
  backend is disabled on macOS and, on 26.1.2, under Wayland.
- **26.2, 26.3 and the 26.4 port:** Vulkan compute for height scans and surface estimates, requiring a
  compute-capable Vulkan device with `shaderFloat64`. On 26.3, compatible Overworld and
  Large Biomes preview batches use a separate CPU climate cache for each batch. This includes
  full columns with up to 784 sample points, even when raw noise is stored. Other supported
  raw-noise batches of at least 768 points can use Vulkan for the six climate channels.
  Biome selection and seed search stay on the CPU. Initializing the device and compiling
  a shader for the first time can take time.

Missing hardware or drivers, unsupported generator graphs and failed GPU work keep the CPU
path available. OpenGL kernels build in the background; work uses the CPU while its kernel
is pending or the compiler is cooling down after a transient allocation failure.

The OpenGL backend can reuse disposable driver program binaries in
`config/world_preview/gpu-cache/`, keyed by shader source, cache schema, GL vendor, renderer,
version and binary format. The binary cache is limited to 128 files and 256 MiB in total,
with a 32 MiB binary-payload limit per entry. The cache can be deleted; missing, corrupt or
rejected entries fall back to source compilation. `-Dworldpreview.gpu.cacheDir=<path>` changes
its directory; an empty value (`-Dworldpreview.gpu.cacheDir=`) disables disk caching.

If linking runs out of resources with binary export requested, the backend retries once
without requesting export. With disk caching enabled, a successful recovery can be remembered
for seven days for that shader and driver. This separate file holds up to 64 entries. Existing
binaries are still tried first; the preference does not disable GPU sampling.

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

*World Preview* adds a `Preview` tab to `Singleplayer → Create New World`.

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

### Find on the current map

Open `Find` and select Structures, Biomes, Waypoints or Find a site. In the first two tabs,
browse the icon-and-name catalog (full IDs remain in tooltips), filter by name or ID, choose a type and set the square range around the map centre (±256,
512, 1024 or 2048 blocks on each axis). Use the current type button to pick a different type.
`Search again` includes newly completed samples. The search reads existing data without
requesting generation. No matches in the cache does not mean no matches in the world.

The result table shows X, Z and horizontal distance in blocks. Scroll with the mouse wheel,
hold the middle button and move away from the press point, drag the scrollbar or use Page Up/Down. Selecting a row keeps its XYZ visible while scrolling; filtering
out the selection clears it. Use Locate to centre the map without changing zoom or Y, Copy XYZ
for the result coordinates, or Save waypoint to mark a result. A saved result cannot be saved
again in the same finder session on the same map. Locating a result moves the viewport and can
trigger normal preview sampling.

Structure and biome searches return up to 256 nearest results. Structure markers are bounding-box
centres, not entrances. Biomes list at most one matching fine preview sample per chunk at map Y;
coarse and intermediate passes do not qualify. Waypoints are scoped to this seed and dimension
and are not limited by range.

### Find a site on this seed

In `Find`, open `Find a site`. Pick a biome from the filtered list or leave it at any
non-water biome. Set maximum height difference, water distance and village distance
independently, then choose `Find sites`. Turning a limit off keeps its draft value. Filtering
the biome list does not change the selection. All enabled conditions must match. For example,
try plains, a height difference of at most 4 blocks, water within 64 and a village within
512. `Edit criteria` changes the search; cancelling the editor leaves the previous results intact.
Use another tab to look for structures, biomes or waypoints.

- Each candidate is a chunk centre inside the selected square. The biome at the current
  map Y must not be classified as a river or ocean. Water distance uses the nearest cached
  river or ocean biome sample at that Y, not an actual water block. Village distance uses
  the nearest cached marker of the five vanilla village types. Both distances are horizontal
  and can use samples beyond the candidate square. Enable structure sampling for villages.
- A height limit or `Flattest first` requires height sampling. The difference is the highest
  minus the lowest of 25 preview values on a 5×5 grid spanning 16 blocks in each direction
  from edge to edge. Missing heights, temporary estimates and unfinished passes do not
  qualify. The preview resolution still applies; this does not guarantee a safe building site.
- Up to 256 results are shown, ordered by distance from the map centre or by height
  difference, then distance. The table shows the measurements used for the search in blocks.
  Select a row to locate it, copy XYZ or save a waypoint.
  Y is the sampled centre height when using heights, otherwise the current map layer.
  No terrain is generated by the query and it does not change the seed or spawn point.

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

### Seed tools

The `Seeds` button in the sidebar opens the seed hub: the seed box with Random and Save, the
search criteria, and the results / history / favourites / saved-seeds tabs.

Choose `Compare Seeds` → `Edit list` to change the automatic shortlist. Clear or uncheck
entries to free a slot, then select any result, including hits beyond the first eight.
`Cancel` discards edits; `Done` compares the changed list. Switch between the world origin
and the map centre to resample the same seeds in the active dimension (±512 blocks along
X and Z, every 16 blocks at Y=64). Hover over a row for the full seed and sampling details.
Comparing seeds does not change the world. `Apply` writes the chosen seed to the world
creation screen; in an existing world, use `Copy` instead.

### World analysis

The `Analysis` button opens the analysis screen; it is shown by default and can be hidden in
`Settings → General → Show analysis button`. Region coordinates define the analysed area, and the
right-hand panel switches between a terrain profile, a height chart and a biome-share
breakdown, next to a stats panel. Click a sampled profile point to switch to the map and
mark its X/Z temporarily. When the chart is expanded, collapse it to use the footer actions.
Save the point to name and colour a waypoint, or return to the map.

### In-game preview

For singleplayer worlds a button is added to the pause menu, so you can open the preview
without leaving the world.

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

**A:** In `Settings → Sampling & Performance`, lower *Preview sampling threads* or turn off
*Enable drag preloading*. Reducing *The amount of samples per chunk* also reduces the work, at
the cost of a coarser preview.

**Q: Will older Minecraft versions be supported?**

**A:** This fork ships for 1.20.1, 1.21.1, 1.21.11, 26.1.2, 26.2, 26.3, 26.4 (Fabric only)
and 26.4.1. Other Minecraft versions are not covered by this fork. For 1.20.x and 1.21 the
original mod remains available, on Fabric, Forge and Quilt.
**Q: Does this run on a server, or in multiplayer?**

**A:** It is client-side and singleplayer-only. Install it on the client; a server does not
need it, and the preview is not available on a server world.

**Q: Where is the config file, and what else does the mod write to disk?**

**A:** `config/world_preview/config.json`. Backups and migrations of older files happen
automatically. Terrain exports land in `config/world_preview/terrain_exports/` and analysis
reports in `config/world_preview/reports/`. Disk preview saves run in the background when
caching is enabled. Closing the preview or exiting the game does not guarantee pending saves
will finish.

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
