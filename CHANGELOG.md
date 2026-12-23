## 1.5.9

This update adds Minecraft 26.4 and 26.4.1 ports alongside seed comparison, map search, site-finding tools and wider GPU acceleration.

_Unless a specific version or loader is noted, changes apply to all supported Minecraft versions: 1.20.1, 1.21.1, 1.21.11, 26.1.2, 26.2, 26.3, 26.4 and 26.4.1. “26.4 port” refers to the 26.4 and 26.4.1 line._

### Features

- Added a Fabric port for Minecraft 26.4 and 26.4.1: one JAR built with Java 25, requiring Fabric Loader 0.20.1 or later and the Fabric API matching the installed game version
- Added a NeoForge port for Minecraft 26.4.1, using Java 25 and NeoForge 26.4.1.3-beta
- Compare up to eight seeds side by side, added from search results, the current preview, saved seeds, history, favourites or manual input. Edit the shortlist without applying a seed, compare around the origin or map centre, and copy or explicitly apply a selected seed
- Added _Find_ to the map: search sampled structures and biome samples by name or ID around the map centre, or browse waypoints for the current seed and dimension. Results are sorted by distance and can be located, copied or saved as waypoints without generating extra terrain
- Added _Find a site_ to the map finder: look for spots on the current seed by biome, local height difference, and distance to sampled water biomes and vanilla village markers. Sort candidates by distance or flatness, inspect their measurements, and locate, copy or save them without world generation
- Map jumps now leave a temporary marker. You can also click a sampled point on the analysis profile to open its map location, and use a separate action to save it as a named waypoint
- New _GPU acceleration_ setting under _Sampling & Performance_ (on by default) controls all GPU sampling passes: Vulkan on 26.2, 26.3 and the 26.4 port, and OpenGL on 1.20.1, 1.21.1, 1.21.11 and 26.1.2. Unsupported workloads and GPU failures fall back to CPU sampling
- On 1.20.1, 1.21.1, 1.21.11 and 26.1.2, OpenGL acceleration uses libraries already included with Minecraft, so no extra libraries are bundled. It requires OpenGL 4.3 with 64-bit shader floats, and is unavailable on macOS or under Wayland on 26.1.2
- Surface estimates are now available on 1.20.1 and 1.21.1: _Prefill surface estimate_ is on by default, and the optional _Surface estimate on the biome view_ adds approximate height readouts (off by default; requires prefill). Estimates never overwrite completed exact heights. Terrain shading and the terrain palette on the biome view remain limited to 1.21.11 and the 26.x line

### Fixes

- Fixed startup crashes with Temperature Bands 3.0.2 on 1.20.1 (Fabric and Forge) and 1.21.1 (Fabric and NeoForge)
- Seed search now checks active structure placement rules before scanning. Unsupported structures such as vanilla strongholds no longer produce a misleading run of misses, and partial or unknown support requires a second confirmation before searching
- Biome searches no longer include coarse or intermediate samples. Map changes now invalidate pending finder results, and switching rows cannot cause accidental duplicate waypoint saves in the same session
- Returning from another seed tool keeps your biome choices without repeating a quick search or applying an earlier result. Stale queued edits cannot overwrite a newer seed choice, and an open waypoint dialog rejects edits after the map context changes
- Zooming and panning are more reliable: consecutive zoom steps no longer restart redraws, slider drags no longer drop after a level change, wheel zoom no longer applies a live pan twice, and a missed mouse release no longer changes the map position
- Rapid viewport changes no longer spend time preparing superseded requests or hand off an older request after a newer one. Obsolete layer preparation can also stop earlier, before tasks are submitted
- Fixed cases where partial batch-submission failures left earlier batches untracked, or canceled tasks registering late after a zoom rebuild blocked the next pass. A failed preview-storage swap now requests a full rebuild
- Fixed staged biome fills sometimes treating coarse passes as complete and skipping finer detail, and full-column refinement re-sampling points that were already done
- Fixed cached map sections occasionally failing to repaint after a failed texture upload or a same-size texture replacement
- Zoom and sampling resolution changes in Settings now stay pending until you select _Done_; _Cancel_ discards them. The final values are applied before deciding whether to resample
- New-world previews now use the same captured datapacks in the sandbox and runtime, including pack order and feature flags. Failed or outdated setup runs can no longer replace the active cached runtime
- Disk-cached previews now use separate cache keys for whole-column and per-layer sampling, and include world generation settings, registries and loaded server data so stale or incompatible cache data is ignored. On the 26.4 port, cache filenames also include the game version
- Terrain exports now use one consistent sampling grid across tiles, and `realHeightPixels` in the metadata counts only pixels measured directly by the height probe rather than interpolated or tile-boundary samples
- On the 26.4 port, canceled or replaced analysis runs can no longer publish results into a newer run, and cancelling an analysis preserves the results it had already published
- Improved floating-point precision in OpenGL spline calculations (1.20.1, 1.21.1, 1.21.11 and 26.1.2)
- OpenGL sampling recovers more gracefully from temporary shader-link or GPU memory pressure through retries and CPU fallback, instead of marking a shader as broken for the session. Cleanup when the game closes is also more reliable (1.20.1, 1.21.1, 1.21.11 and 26.1.2)

### Improvements

- Settings are reorganised into General, World & Biomes, Map Style, Heightmap, Sampling & Performance, and Cache & Export. Smaller windows get a compact category selector, and _Restore Page Defaults_ now affects only the open page
- Reworked the map finder with an icon-and-name catalogue, themed controls, and an aligned results table for coordinates, distances and site measurements. Drag with the middle mouse button to scroll the catalogue, results and site biome list; selected coordinates stay visible while scrolling
- Site criteria now have separate switches and values, a searchable biome list and sampling hints
- Comparison rows explain their sampling window and estimated score (new text available in English, Simplified Chinese, Russian and Portuguese)
- Biome and site lookups keep only the best matches up to the requested limit. Multi-hit seed searches also keep the ranked results requested while still using the full search budget and counting every hit
- Large biome-sampling queues now start with a quick wave of batches around the centre of the missing area before spreading the remaining work across workers. Queue checks also skip already-sampled or already-queued chunks earlier, reducing repeated work
- Biome counts in the sidebar can update after sampling settles without forcing a full map repaint or texture upload
- Faster map rendering: contour lines, hillshading, noise-view terrain overlays and isolines avoid repeated calculations and lookups. On 1.21.11 and the 26.x line, the biome-view terrain palette also precomputes height colour blends
- Hover readouts and terrain exports now batch storage reads and reuse buffers, reducing repeated locking and memory allocations
- Background disk-cache saves now combine pending writes to the same file, and clearing the cache invalidates older queued writes
- OpenGL compiles shader variants only when needed instead of building unused variants up front (1.20.1, 1.21.1, 1.21.11 and 26.1.2)
- On 1.20.1, 1.21.1, 1.21.11 and 26.1.2, an optional OpenGL shader-binary cache can reuse compiled shaders across sessions, reducing repeat compilation (default folder: `config/world_preview/gpu-cache/`). When disk caching is enabled, successful link-retry preferences can also be remembered for seven days
- On 26.3, compatible vanilla biome and preview batches reuse climate samples, biome resolvers and batch-local CPU samplers instead of recalculating them repeatedly. Custom or wrapped biome sources keep their existing sampling paths
- On 26.3, larger supported raw-noise height batches can evaluate climate channels on Vulkan when _GPU acceleration_ is enabled. Uncertain results are rechecked on the CPU, while smaller batches, unsupported graphs and custom wrappers stay on or fall back to the CPU. Seed search remains on the CPU
- On the 26.4 port, compatible Overworld and Large Biomes previews reuse climate values across layers instead of recalculating them for each layer
- On the 26.4 port, Vulkan height scans describe regular corner grids with compact parameters, and CPU height checks keep their original density inputs while reusing scratch buffers within each scan
- On the 26.4 port, the minimap skips unnecessary repainting and texture uploads when visible biomes are unchanged. Measurement lines draw only visible samples without shifting them when either endpoint is off screen
- On the 26.4 port, staged-fill cleanup avoids scanning unrelated sections. Completed fills keep their fine-detail marks, while abandoned fills clear them so affected chunks can be sampled again
- On the 26.4 port, terrain export workers write directly into the final image buffers instead of allocating and copying per-tile arrays, and the PNG encoder always releases its compressor on completion, failure or cancellation

### Known Issues

- On NeoForge 26.4.1, previews of custom dimensions can differ from the generated world if the dimension uses `neoforge:seed_override` to override the world seed
- On 1.21.1 NeoForge with Temperature Bands 3.0.2, the refined humidity algorithm (mode 3) can make new-world previews CPU-intensive, especially with _Store raw noise_ enabled. _Terrain Overlay on Noise Views_ can also add a separate height scan even when heightmap sampling is off. If you only need the biome map, turn off both options to reduce the load without changing world generation

## 1.5.8

### Features

- The biome view can paint a terrain map. The opt-in _Terrain palette on the biome view_ setting replaces biome colours with height-based colours — water by depth, a beach band on the land side of the shoreline, then grass, forest, rock and snow — plus a fixed 4x4 ordered dither that breaks up flat bands. It works independently of _Terrain shading on the biome view_, widens the height scan to the dimension floor so deep ocean floors are coloured, and reads the exact height layer instead of the surface estimate, which is only a lower bound and would paint most lowland as sea. On 1.21.11 and the 26.x line
- Reworked the biome-view _Shading quality_ tiers: _Low_ samples every second height cell, _High_ uses the full sampled field, and _Ultra_ shades one sample per texture pixel with the full light range and a hypsometric tint (snow on high ground, rock on steep slopes, depth tint in water). The old every-fourth-cell tier is gone; a stored 0 migrates to Low. On 1.21.11 and the 26.x line
- Rebuilt the preview minimap: one biome sample per pixel (no more speckle at biome borders or shimmer while loading), bounds taken from the sampled cells, a compact corner card below the tool row with a white viewport box, and the viewport jumps when clicked or dragged

### Fixes

- Fixed height scans at sample strides 8 and 16 advancing only the right slice and dropping the left one, so paired columns could come from different X positions. Affects the heightmap view, the noise-view terrain overlay and hover heights on 1.20.1 to 26.2
- Fixed terrain exports whose origin is not aligned to the 4-block noise cell grid sampling shifted columns; the sampler now anchors its NoiseChunk groups on the same world cell lattice the chunk uses internally (1.20.1 to 26.2)
- Fixed the terrain export's exact scan starting below the preliminary surface estimate, so terrain above it — amplified terrain, floating islands — could stay hidden; the scan now covers the full configured height range (1.20.1 to 26.2)
- Fixed terrain exports drawing contour lines when the contour option was off
- Fixed the terrain export's storage-backed biome lookup reading a single biome per export tile when the pixel spacing was below 4 blocks, which painted large single-biome rectangles in a 3-block export; the bulk read now maps every pixel through its own quart cell
- Fixed the 1.20.1 raw climate query casting the biome source to MultiNoiseBiomeSource and bypassing the actual source; the request now queries the active source and shares its six values with it
- Fixed canceling a WorkBatch not reaching work units added after the batch was built, and a canceled batch still starting units that were queued behind it
- Fixed a late surface estimate overwriting columns that had already received their exact heights (1.21.11 and the 26.x line)
- Fixed mods that read a NeoForge config value from a constructor hook while the preview builds its dummy level caching the fallback default before the server config loaded; such reads now return the default without loading or caching it. On Fabric 1.21.1 the same guard is applied when Forge Config API Port is installed, and only then

### Improvements

- Exact height scans, the surface estimate prefill and terrain export heights can run on the GPU on 26.2 and 26.3 when Vulkan is available, sharing the preview's device. The density graph is evaluated in float with double coordinates; columns whose density is near zero or non-finite are rechecked on the CPU with the original graph, and an unsupported graph, missing Vulkan, failed shader compilation or device loss falls back to the CPU scan
- Non-grid-aligned export grids evaluate their 4-block corners once in a separate GPU pass, reduce heights on the device and read back only the resulting heights
- Vulkan dispatches reuse their mapped input, output and noise-layer buffers, command buffer, descriptor pool and pipeline cache across calls; noise layers are re-uploaded only when their bytes change
- The 26.3 CPU height scan evaluates density over Y slabs with the bulk volume API instead of one sample per block, so each interpolation cell's corners are evaluated once and lower slabs are skipped once every column has found its surface
- Shade and channel blending uses exact precomputed byte tables, and the height field is transferred to the texture in contiguous NativeImage rows instead of one fillRect per cell; cells that the final field pass always overwrites are no longer painted twice. The legacy ABGR conversion stays at the sink on 1.20.1/1.21.1
- Terrain export post-processing is cheaper: contour endpoints compare against exact midpoints instead of dividing floats and use precomputed blend tables; the contour component filter uses a bitmap and a primitive queue and streams large components instead of buffering them; the coordinate grid precomputes its columns; the contour pass only runs when contours are enabled
- Raw climate values and the biome lookup share one request's six values on 1.20.1 to 26.2, but only when X, Y and Z are all 4-aligned; other points and third-party biome sources keep their original functions
- The biome-view Ultra tier also samples the surface estimate at one quart instead of one per 16 blocks when no exact height layer is sampled (1.21.11 and the 26.x line)
- Terrain export and surface-estimate cancellation now interrupts the running scan, and a canceled estimate region is refilled instead of being reused half-filled

### Internal

- Added a flat, inspectable density-function plan and a slot-based schedule on 1.21.11, 26.1.2 and 26.2 as the CPU reference for the Vulkan evaluator; node types the plan cannot express keep the vanilla compute path
- Added an optional mixin plugin on Fabric 1.21.1 and the NeoForge config-value guard used during preview setup
- The export height samplers validate their grids; the 1.20.1 to 26.2 sampler also accepts an injectable NoiseChunk construction/access boundary for headless tests
- Added GPU parity suites against NoiseChunk, getBaseHeight and vanilla interpolation, plus renderer, export, estimate-cancellation and publish-order tests

## 1.5.7

### Features

- Opening the preview no longer freezes the game on a black frame while the runtime is built: datapack copying, the resource reload and dummy-server creation run on a background executor
- The loading overlay reports the current setup stage and the elapsed time, and logs the per-stage durations when setup ends
- The heightmap view and the noise-view terrain overlay are prefilled with relief while the exact scan runs, then replaced column by column. New setting: _Prefill surface estimate_, on by default. Available on 1.21.11 and the 26.x line; not offered on 1.20.1/1.21.1
- The surface estimate can also fill the biome view, giving the hover, measure and coordinate readouts a height when no height layer is sampled (_Surface estimate on the biome view_, off by default; requires _Prefill surface estimate_). The readings stay approximate because nothing replaces the estimate. Available on 1.21.11 and the 26.x line
- The biome view can be shaded with the heightmap view's hillshade (_Terrain shading on the biome view_, off by default), using the same azimuth, altitude, ambient and exaggeration settings. Without a sampled height layer it uses the surface estimate. Available on 1.21.11 and the 26.x line
- The biome-view shading has a _Shading quality_ tier: Low, Medium, High (default) and Ultra. Low and Medium sample the relief coarser; Ultra interpolates it to twice the resolution. Biome colours keep their full resolution at every tier
- Reopening the preview reuses the dummy runtime while the datapack set, pack selection and feature flags are unchanged (_Reuse runtime cache_, on by default). Seed, dimension and view settings are rebuilt per setup

### Fixes

- Fixed a superseded preview setup clearing the loading progress of the newer setup that replaced it
- Fixed a fast drag ending over unloaded terrain dropping the coarse samples and re-sampling the whole viewport at full density; the release now continues the staged fill from the quarter lattice
- Fixed _Reuse runtime cache_ and _Prefill surface estimate_ being reset whenever the settings screen applied its pending copy
- Fixed the cached runtime closing the running server's resource manager and level storage when its sampler was torn down; the preview now only closes what it owns
- Fixed enabling the noise-view terrain overlay not rebuilding the height layer, so the deep columns it tints stayed empty
- Fixed changes to the height range, noise storage, visual-range limit or colour map leaving permanent holes in an existing preview; they now force a rebuild
- Fixed the hover panel reporting a structure from the previous world after a reload
- Fixed "locate this structure" failing unless the cursor was already over a structure icon
- Fixed a failed work unit being logged twice
- Fixed closing the settings screen or switching tabs blocking the render thread while a running work unit drained
- Fixed hover reads allocating a storage section just to read "not sampled", which also inflated the sampled-area statistics
- Fixed the preview level's storage access never being closed when it owned one
- Fixed the on-disk preview cache never matching across sessions because the world identity changed on every game start
- Fixed writes landing during a save being marked as already saved and lost on close
- Fixed the create-world preview missing biomes added by Lithostitched biome injectors such as Regions Unexplored; the preview now replays the biome-injection pass for each seed. Worldgen modifiers and surface rules still do not apply

### Improvements

- The statistics overlay's second line reports how many chunk columns of the active layer have completed sampling instead of counting pre-allocated sections, and is re-scanned at most four times a second
- The first viewport is filled in three nested stages (one biome point per chunk, four, then the configured density), each sampling only the points the previous stage left out. The start level adapts to the viewport size, and cached openings skip the fill
- Loading only repaints sections whose sampled values changed since the last pass
- Closing the preview writes the disk cache on a background thread instead of behind a "Saving preview" screen
- The structure hover panel reports the structure's bounding-box size in blocks next to its name and centre
- Structures use one name helper across the sidebar, the hover panel and the analysis screen, so the same structure cannot appear under different labels
- The analysis screen remembers its region, so a terrain export opened later starts from the last analysed area
- A background seed search that finishes while the preview is open announces the found seed on the map
- The seed search status line is built from translated components, so a language switch applies without reopening the screen, and a failed search reports its attempt count
- List rows and structure icons now show their declared tooltips, and an item-icon structure's hit box matches its 16x16 icon
- The sampling-settings page keeps its controls in sync with the config after a rebuild or reset; the structure button in the collapsed rail is disabled when structure sampling is off, and the heightmap view unlocks when the noise-view terrain overlay is on
- The search-distance slider is capped at the value the search itself clamps to
- The analysis report lists each nearest structure's registry id alongside its display name

### Internal

- Added a single-entry `PreviewRuntimeCache` keyed by a SHA-256 of the datapack file listing, pack selection, feature flags and registry key set. It owns the temp world, level storage, pack repository, resource manager and loaded server resources; `SampleUtils` borrows them, and an evicted entry is torn down after the previous sampler is gone
- The surface estimate keeps its own per-chunk completion marks, at the sampling lattice level, which the queue probe ignores; a coarser pass is re-estimated by a finer queue and an in-flight estimate is not resubmitted. It is capped to the dimension's noise grid, skips chunks that already hold exact heights, and uses one sample per 16 blocks (was 8). Units are grouped by field region in batches of at most four
- Biome-view shading shares the heightmap hillshade pass over one colour/height field, shades only cells with a known height and forces a full raster. Medium and Low render the shade on a factor-2/4 grid and expand it; Ultra renders on a bilinearly supersampled 2x field, falling back to the full field on very large viewports. On the biome view the estimate keeps the height layer's queue rank, ahead of structures
- The work-unit failure record lives only in the batch, which knows whether a failure is the first in its batch
- Added a shared statistics-overlay coverage cache with the same cooldown as the minimap rescan, reset whenever the render context changes
- Removed the unused `ConfigSlider` widget and two leftover export-image component constants
- Dropped the client-start timestamp that was never read, along with the statistics toggle's claim to show elapsed time
- Extended the analysis-report exporter tests to cover the structure id table and its omission when absent
- Sampled sections carry a write version that the renderer uses to skip unchanged sections; cache writes run on a single low-priority daemon thread
- Section completion tracks three nested lattice levels (single, quarter, full), with separate sweep semantics for a finished versus an abandoned staged fill; refinement units fall back to the plain sampler when a chunk missed the previous stage

## 1.5.6

### Fixes

- Fixed the structure layer staying empty with Goety: Revelation installed: the mod's structure generator reads the owning level from the preview's level stand-in, which threw on every structure sample and left the layer blank; the preview level now reports the backing level, and still throws when none is attached
- Fixed blocky artefacts in the heightmap layer where columns that never hit an opaque block — open ocean floors, terrain above the sampled height range — read back a neighbouring column's height and were shaded as if they had been sampled; they now carry an explicit "not sampled" marker, and the compressed storage reserves a dedicated map slot for it so those cells can no longer be overwritten by later heights
- Fixed the sample-resolution setting rebuilding the whole preview twice for a single change: the first rebuild used the outgoing resolution and was discarded before it finished
- Caches written by earlier versions are re-sampled once instead of being reused, since their never-sampled height columns cannot be told apart from real samples

### Improvements

- The noise views can be read against the terrain: an opt-in overlay tints water columns by depth, draws a line along shorelines and shades land by slope. Off by default, skipped where the worldgen fluid is not water, and the height scan widens to the dimension floor while it is on so deep ocean floors are tinted too
- The noise views can draw isolines that split each field into a configurable number of bands (off by default; the peaks & valleys view is excluded because it displays a nonlinear transform of the raw value)
- The frame-time readout now also reports how often the expensive re-render path runs and what it costs (average and worst case), and the same numbers are written to the log every 10 seconds even when the readout is hidden
- Terrain map export reports progress once per tile instead of once per pixel row, which removes a contended cross-thread counter update from the export's inner loop; cancellation is still checked every row
- Hover queries no longer rebuild the noise-channel flag array on every call

### Internal

- Removed dead code: the preview level's unused chunk cache and (on Minecraft 1.21.11 and the 26.x versions) its unused biome registry, the compression-statistics debug method and its map-size accessor, three never-called validation hooks whose clamping is already applied by config normalization, and the superseded analysis cache signature
- The block-level storage concurrency test moved into the shared test sources, so it now runs on every supported Minecraft version and both loaders — including the 26.x versions, which previously had no coverage for it
- The preview cache key now encodes the noise-view terrain overlay, since enabling it changes the sampled height range; older caches re-sample once instead of reusing a shallow height column

## 1.5.5

### Fixes

- Fixed the exported terrain map PNG showing red and blue swapped on Minecraft 1.21.11 and the 26.x versions, and the same swap on the export screen's legend swatches
- Fixed the terrain map export failing with out-of-memory on extreme coverage radius and resolution combinations: such combinations are now rejected up front with an explanation on the export screen
- Fixed the profile direction button on the analysis screen not switching on Minecraft 1.21.11 and the 26.x versions
- Fixed mouse buttons acting as the wrong button on Minecraft 26.3: right-click actions such as copy coordinates and list context menus fired on left click, while left-click actions such as list selection, measure points, spawn pins and waypoints did not respond
- Fixed the spawn point override: the pinned spawn only applies to the world being created, opening an existing world first no longer touches its spawn, and a failed apply is logged instead of silently counting as applied
- Fixed resources leaking when the preview screen was closed while a settings reload was still running

### Improvements

- While the map is dragged, the biome layer now samples one sample per chunk and the detail layers (structures, heightmap, intersections and the adjacent Y layers) wait for the drag to end; the coarsely filled area is re-sampled at full resolution in place on release. The behaviour is on by default and has no setting of its own yet
- Closing the preview no longer rewrites the on-disk preview cache when nothing new was sampled since it was last saved, so a browse-only session skips the full save pass
- Consecutive zoom steps — wheel ticks and slider drags — now share a single re-render inside a short window instead of paying one full re-render per step; the map level still applies immediately and the view is at most one window behind
- Reworked the terrain map export screen layout: settings, status and the category legend now sit in outlined panels matching the seed search and analysis screens, the export/settings tab pair is gone, the layout no longer overflows small gui heights such as GUI scale 4, and the progress bar keeps showing its percentage and coloring failures red
- A refused export start now reports the reason instead of doing nothing
- A batch export no longer aborts the remaining dimensions when one dimension fails, and batch runs now show elapsed and remaining time like single-dimension exports
- Reworked the analysis screen's biome share table: holding the middle mouse button autoscrolls it at a speed set by the cursor's distance from the press point (it keeps scrolling while the mouse holds still), the wheel scrolls three rows per step with a short glide, and a scrollbar on the right edge tracks the visible range, jumps under the cursor on press and drags 1:1; on layouts too small for a single table row the stacked-bar header collapses to the title, diversity line and biome bar. The same middle-press autoscroll and short wheel glide now cover the analysis overview panel, the settings pages, the biome and structure lists, the seed search lists and the terrain export history, whose scrollbar strips also jump under the cursor and drag 1:1; the export history keeps every entry
- The analysis screen's terrain export and structure waypoint actions joined the report and back buttons in one footer row beneath the panels
- Terrain map exports can overlay a coordinate grid (16 to 4096 blocks, opt-in per export) and write an optional grayscale heightmap PNG next to the terrain PNG; the export metadata JSON now also carries per-category pixel counts
- The analysis screen gained an Export This Region action that opens the terrain export screen prefilled with the analyzed area
- The in-game preview now remembers the last map position between sessions; an opt-in Open preview at player setting anchors the initial view on the player instead
- The hover panel can show the sampled temperature, humidity, continentalness, erosion, depth, weirdness and peaks-valleys values behind an opt-in setting, measured distances show the surface height difference between both endpoints, and viewport PNG exports write a JSON sidecar with the seed, dimension, world identity and view center
- The analysis screen's structure rows are clickable to add a waypoint, and a footer button drops every structure in the analyzed region into the waypoint list at once
- Terrain map exports append to a history file and the export screen browses the full history; clicking a row copies the exported file's absolute path
- Holding Ctrl while right-clicking a seed search result saves it to the saved-seed library, and the history view gained a button that clears all non-favorite entries
- Right-clicking a waypoint pin on the preview map copies a /tp command with the waypoint's coordinates
- Terrain map exports can color the map per biome (opt-in): every pixel takes the biome's preview color — the same colors the preview's biome view uses, including user overrides — instead of the nine terrain categories, and the export metadata JSON carries a per-biome legend mapping every used color to its biome id and name
- Terrain map exports sample biomes at the Y layer the preview is scrolled to instead of a fixed Y 64, so the exported map matches the layer being viewed and the storage fast path applies to it; every dimension of a batch export samples at that same layer and the metadata JSON records it

## 1.5.4

Minecraft 26.3 and Minecraft 1.20.1 are now supported: 26.3 on Fabric and NeoForge, 1.20.1 on Fabric and Forge.

### Fixes

- Fixed the settings screen Reset buttons doing nothing or snapping to the wrong value: each page's Reset now restores that page's defaults
- Fixed the exported terrain height field giving peaks the lowest value instead of the highest
- Fixed a single malformed entry discarding a whole resource file: biome colour maps, structure maps and colormaps now skip the offending entry and keep the rest
- Fixed mod compatibility on Fabric: installed mods are enumerated again, so the modded chunk generator adapters are selected again
- Fixed contour lines breaking up on sloped terrain and the hue bar drawing a black-to-white gradient instead of the hue spectrum
- Fixed a shared icon image being freed twice, the render-complete marker being recorded before the preview texture was generated, and two cross-thread state paths reading stale or torn values
- Fixed the heightmap scan missing the topmost partial noise cell when the visual Y-range limit was on, and the preview disk cache not distinguishing height sampling settings: existing caches recompute once after this update
- Fixed the preview keeping the previous zoom scale after changing the resolution on the settings screen
- Fixed the floating biome and structure panels covering the rail buttons and the scale bar so that covered text no longer shows through, and the Waypoints and Measure buttons scrolling their labels inside the button
- Fixed empty-state hints in the analysis panels overflowing narrow panels: over-wide hints now wrap or are clipped to the panel

### Improvements

- The analysis area is now enabled by default, matching the seed search button
- The analysis screen's right column now has a Map tab beside the Profile, Heights and Biomes tabs, and all four pages share one area that ends at the same bottom edge
- The profile direction button moved into the profile page's title row; box-selecting on the map switches to the map page, and starting an analysis switches to the profile page
- The scale bar on narrow maps is more compact
- An Expand control opens the current analysis page as a near-fullscreen overlay; Collapse, Esc or the inventory key return to the panel layout, and the tab row stays usable inside the overlay
- The floating panels open directly below their toggle button and size their width to the longest list entry

### Internal

- Added tests for the settings Reset button, the terrain classifier, the heightmap scan bounds, the preview cache key, the contour landing points and render settings round-trips
- Added tests for the floating panel width policy and the overlay tab layout

## 1.5.3

### Fixes

- Fixed the analysis screen layout on small windows: the profile chart and chart tabs no longer overlap the footer buttons, and the overview panel reaches the bottom of the screen
- Fixed a phantom selection band at the right edge of the region coordinate fields
- Fixed the map border overlapping the seed row buttons
- Fixed the spawn score ignoring nearby structures, mis-scaled slope scoring and a distorted water share when the preview layer is underground

### Improvements

- Noise maps (temperature, humidity, continentalness, erosion) now draw smooth gradients instead of color bands, aligned with real biome boundaries
- The "Analysis" button moved to the sidebar, below the Seeds button
- The world analysis screen was rebuilt in the seed search style: region coordinates now define the analyzed area, a stats panel with spawn score, a terrain cross-section, a height histogram, biome/terrain share tabs, map box-selection, structure distances, and CSV/JSON reports
- The mouse wheel and the settings screen share one zoom ladder (16 down to 1 pixels per chunk); zooming applies instantly instead of rebuilding the map, and hitting a limit shows a hint
- A scale bar with a zoom slider sits in the bottom-left of the map: click or drag it to change the zoom level

## 1.5.2

### Improvements

- Opening the settings screen or switching preview tabs no longer discards sampled map data - returning is now instant instead of a full rebuild, and changing only the seed no longer reloads game resources
- Preview maps render noticeably faster, especially worlds loaded from the cache and in terrain-height mode; idle frames now do almost no work
- Sampling is faster, seed searches with multiple criteria finish sooner, and multi-dimension terrain export is much quicker
- Waypoint and hover-tooltip rendering cost per frame reduced
- The seed search screen has been redesigned: a grouped criteria panel with full-height biome color bars on the left, a tabbed results panel with empty-state hints on the right, and a new More Search Options sub-screen for the advanced parameters

### Fixes

- Fixed seed history and favorites rows drawing the seed twice with overlapping text for entries recorded without a search label
- Fixed list rows rendering displaced and clipped until the first scroll (affected the biome picker, search results and other shared lists)
- Seed comparison no longer marks text (non-numeric) seeds as unavailable
- Fixed the structure picker showing no icons for texture-based structures (only the two item-based ones appeared)

## 1.5.1

### New Features

- The seed search screen is now a unified "Seeds" hub: the seed box with Random and Save buttons lives inside the screen, and results, history, favorites and saved seeds are tabs of one shared list; the old sidebar Seeds list was removed

### Improvements

- Preview maps load and draw noticeably faster: dragging feels more responsive, and the minimap, per-pixel noise effects and the analysis screen are much lighter
- The saved-seeds workflow works again: the current seed is marked, clicking a saved seed applies it, and saving takes effect immediately
- Seed search runs on several worker threads for faster hits; typing a new seed re-samples after a short pause instead of on every keystroke

### Fixes

- Fixed the y-intersections view staying black when its data had not been sampled yet
- Fixed the waypoint naming dialog opening empty and crashing
- Fixed multi-dimension terrain export flattening deep and tall dimensions
- Seed searches are more robust: restarting no longer gets blocked by a just-stopped search, a crashed search no longer hangs, and searches no longer time out after 30 seconds

## 1.5.0

### New Features

- Added seed search with multiple criteria: combine a biome criterion (up to 4 biomes as an any-of group, chosen in a filterable picker) with a structure criterion (villages, bastions, ancient cities, ...); all criteria must pass for a seed to hit
- Search results are ranked (best first) and limited by the configurable number of hits; the search anchor can be the map center or the world origin
- Added search history & favorites: persisted to config, click a row to re-apply a seed, shift+right-click to favorite it, right-click to delete it
- Right-click a biome in the biome list to open the seed search screen pre-filled with that biome; the search starts automatically
- Structures are picked in a dedicated structure selection screen with a filter box, item icons and a "None" row
- Added map waypoints: named, colored pins persisted per seed/dimension; left-click the map to place one via a naming dialog, right-click a pin to remove it
- Added a measure tool: two clicks on the map measure distance and axis deltas, right-click clears the measurement
- Double-click a structure in the structures list to center the map on its nearest instance
- Added analysis report export: the analysis screen can export the biome share table as CSV plus a JSON summary into config/world_preview/reports/
- Added multi-dimension terrain export: batch-export terrain maps for every dimension of the current seed with per-dimension progress and cancel support, optionally with a block-coordinate grid overlay
- Added spawn analysis: the analysis panel shows a spawn quality score (0-100) with reasons and lists the region's top 5 biomes with their share and rarity stars
- Added a seed comparison screen: compares the current seed with up to seven saved seeds by biome diversity, water share, most common biome and spawn score
- Structure criteria support random-spread structures; concentric-ring structures such as strongholds are not supported yet

### Improvements

- Searches now run in the background: starting a search returns to the preview map, reopening the seed search screen re-attaches to the running search or shows the last result, and leaving the screen no longer cancels it (Stop cancels explicitly)
- The default number of search results was lowered from 5 to 1
- Compacted the seed search screen: criteria controls are laid out three per row across two rows, the biome picker and results list sit side by side, and the layout adapts to the screen height so nothing overlaps or falls off-screen
- Added a back button to the seed search screen and to the seed comparison screen
- The seed search button now uses the sidebar rail style below the Biomes/Structures/Seeds buttons and can be hidden via the new "Show seed search button" setting (default on)

## 1.4.2

### Fixes

- Fixed preview map not loading when dragged to certain positions — queue handshake is now locked, and the viewport force-requeues unsampled areas when sampling is idle
- Fixed initialization failure from cross-loader configs — dimension identifiers with null namespace/path are now treated as unset and rewritten as `"namespace:path"` strings

### UI

- Preview page: unified Biomes / Structures / Seeds rail buttons (gray-to-black translucent theme); selected tab no longer darkens its background — marked only by outline and full-white text, all three identical at rest

## 1.4.1

### Fixes

- Fixed a `NullPointerException` crash caused by GLFW mouse button state polling (thanks to the contributor of PR #1)

### Improvements

- Removed unused code

## 1.4.0

### New Features

- Added a biome colour intelligence system: biomes the mod does not know (from mods and datapacks) are no longer coloured by a hash, but resolved through layers — exact overrides, climate category, vegetation affinity, elevation and colour temperature — with Lab-space blending between adjacent biomes
- Added a biome rarity analyzer: rare biomes in the viewport get a luminance boost and a warm halo, common biomes are dimmed slightly, so rare biomes stand out without making the map unreadable
- Added per-noise-type colour gradients: temperature, humidity, continentalness, erosion, depth, weirdness and peaks/valleys each get their own gradient, with sRGB or Lab interpolation and optional banding for a topographic look
- Biome display names are generated from the biome id (for example `snowy_taiga` → `Snowy Taiga`)

### Improvements

- **The scroll wheel now zooms the map by default** — it used to move along the Y axis. `Ctrl`+scroll always zooms and `Alt`+scroll always adjusts Y, whatever the setting says
- Chunks nearest the viewport centre are now sampled first (centre-out spiral instead of a random order), which makes the map appear to load several times faster
- Fixed the early-abort guard preventing the same range from being re-queued, for example after a drag
- More accurate world-to-screen mapping (double-precision arithmetic)

## 1.3.5

### New Features

- Added terrain map export: export the terrain distribution of the current seed as PNG images from the General settings page, with a configurable radius and blocks-per-pixel resolution, classification into 9 terrain categories, an optional contour overlay and progress with remaining-time estimate; saved to `config/world_preview/terrain_exports/`
- Added hillshade rendering: simulated sun illumination over the heightmap view for a better sense of 3D terrain, with configurable azimuth (0-360°), altitude (0-90°), ambient light (0-1) and vertical exaggeration (0.1-5.0)
- Added contour lines: topographic contours over the heightmap preview, with a configurable interval (5-64 blocks) and optional minor lines at one fifth of the interval (major lines brown, minor lines olive)
- Added config backup, loading and version migration

### Improvements

- Large-area terrain export is much faster thanks to a lightweight biome sampler

## 1.3.4

### New Features

- Added spawn pin mode: a `Spawn` button next to the settings button in the world creation preview toggles pin placement; left-click the map to place or move the pin, right-click to remove it
- The pin's coordinates are applied as the world's spawn point when the world is created — no cheats required
- The spawn pin is only available during world creation, not in the in-game preview

### Improvements

- The button text reflects the current state (`Spawn` / `Spawn ✓`), and the pin coordinates are saved to config and restored when the world creation screen is reopened

## 1.3.3

### New Features

- Added seed search (first version): right-click a biome in the biome list to search seeds containing it
- Added a visible-block count to the biome list, and a toggle for the analysis button
- Added search settings (minimum area share, maximum distance)

### Improvements

- Reorganized the settings page into sections

### Fixes

- Fixed feedback on the PNG export button