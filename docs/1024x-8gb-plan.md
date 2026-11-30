# 1024x packs on 8 GiB GPUs

## Goal and constraints

Load and use a 1024x resource pack on an 8 GiB GPU with lower startup memory,
faster loading, smooth movement and correct albedo, PBR, animation and items.
Keep nearby textures sharp wherever possible. If the working set cannot fit,
prefer a temporary lower-resolution fallback to exceeding an AtlasStream
allocation limit; measure and report that fallback rather than hiding it.

An 8 GiB card does not provide 8 GiB to this mod alone. Minecraft, Iris, the
shaderpack, the driver, the desktop and other applications also use GPU
memory. AtlasStream can bound its own allocations and leave headroom, but
cannot guarantee a system-wide ceiling against allocations it does not
control. System RAM is a separate constraint: avoid solving VRAM pressure by
retaining an unbounded collection of decoded 1024x images in RAM.

Change one behavior at a time, retain a working fallback, and compare the
same pack, world, settings and movement before and after each change. Do not
patch a specific shaderpack. Keep source normal and specular maps intact and
preserve the existing PBR appearance. Ask for a full restart when testing a
new build.

## Status, 2026-11-29

Done (details and measurements are in the sections below, kept for reference):

- PBR kept vanilla; only albedo is reduced.
- Near atlas slot scaling: per-sprite 1/2, 1/4 and 1/8 slots by distance
  (8/14/28 blocks), with the slot-free and fragmentation bugs fixed.
- Parallel mip generation: 50 s to 10 s, warm reload about 100 s to 28 s.
- Iris portal animation freeze fixed.
- VRAM budget: near atlas capped to 25% of GPU memory (NVIDIA detection) with
  adaptive thresholds; Iris virtual cache cut from 768 to 256 MiB. javaw on the
  5080 with an 8 GiB budget: 8.9 GiB to 6.1 GiB.
- Rejected after measuring: low-atlas shadow pass (no gain), larger atlases,
  mip tiering without slot scaling.
- Shader-off reload heap issue: bounded PBR source cache prevented the previous
  5.1 GiB retained `int[]` growth; repeat reload completed without crashing.
  Follow-up LRU reduced the user's observed pause to about one second.

Open:

- Laptop loading hang (waiting for the user's friend's log).
- Bounded decode during pack loading (step 2 below), PBR reduction time (about 8 s).
- Frame spikes of 1 s or more, cause unknown; per-frame subsystem diagnostics
  are implemented and awaiting a capture.
- Real 8 GiB hardware measurement (steps 1 and 6).
- Pinned: smaller far normal/specular (about 500-600 MiB; needs a shader change).
- Steps 3 and 5 (virtual terrain path, retiring the near atlas) are not started.

Next tasks, in order (not started unless noted):

1. Frame spikes of 1 s or more: use the new slow-frame report to correlate
   rescale, upload and eviction work with the longest frames.
2. Bounded PBR cache reload: no crash and memory stayed bounded; confirm visual
   correctness and watch whether the approximately one-second pause persists.
3. Bounded decoding during pack loading (step 2 below); wait for the laptop log.
4. A fallback budget for AMD and Intel GPUs, where memory detection is unavailable
   and the 4096 MiB config budget is too high for 8 GiB cards.
5. Parallelize the PBR reduction (about 8 s of a cold build).
6. Unit tests for the rescale and free-slot paths where the slot-scaling bugs lived.
7. Cleanup: the `wt-*` bisect worktrees and the `nearMipTiering` alias.
8. Unlikely: smaller far normal/specular (needs a shader change and reopens
   "PBR stays vanilla"), and steps 3 and 5.

### Shader-off reload heap test, 2026-11-29

The earlier shader-off reload reached 7.6 GiB heap use, with 5.1 GiB in live
`int[]` arrays, then crashed with `OutOfMemoryError`. The crash report's top
stack was Ixeris event polling, not the allocation site.

With `-Datlasstream.pbrSourceCacheMiB=256` (default), a repeat reload completed
without crashing. Immediately afterward, heap use was 5.2 GiB and `int[]` was
304 MiB; after collection, heap use was 1.7 GiB and `int[]` was 301 MiB. The
user experienced a prolonged 0-FPS freeze before recovery. Repeated virtual
PBR source-geometry warnings for the same sprites suggest the bounded cache
was rebuilding evicted sources too often. A follow-up added access-order LRU
touching and bulk pixel access to reduce that churn. On the follow-up shader-off
reload, the user reported only about one second at 0 FPS, then recovery. Heap
after a collection was 1.6 GiB and `int[]` was 384 MiB. The reload completed
without crashing; repeated source-geometry warnings remain, so rebuild churn
and visual correctness are still being checked.

The frame-timing report now retains the ten slowest frames over 50 ms and prints
near refresh/pressure/evictions, sprite preparation, uploads, Iris sampler
refresh, decommits, Sodium batch clears, filtering and animation timing for each.
One 30-second sample reported 41.8 FPS, avg 13.98 ms, p95 21.97 ms and max
94.69 ms; 9 frames exceeded 50 ms. None overlapped meaningful AtlasStream work
(near refresh peak 38.4 ms, pressure 2.2 ms total, 2 evictions; upload peak
9.5 ms). No 1-second spike occurred, so the rare stalls remain uncaught. The
first report mislabeled offsets in milliseconds as seconds; corrected before
the next capture.

### Shader-off tile streaming speed, 2026-11-30

With shaders off, the user saw only a ~4-block sharp circle that restarted when
moving, and blocks were slow to turn high resolution. Findings and changes:

- Every streamed tile was built three times (albedo, normal, specular), though
  nothing samples the normal/specular tiles. Without a shader pack only albedo is
  built and cached now. The same budget holds about 3x the tiles (10,920 -> 32,761
  at 2.66 GiB) and tiles build about 3x cheaper.
- Queued tile requests kept the distance from when they were queued, so tiles near
  where the player used to be were built first. Requests now refresh their
  distance on each re-request epoch (about every 5 s).
- A 30 s walk built ~15k tiles with 4 or 6 build threads alike, so building was
  not the limit. Uploads were: the upload step ran only on the 20 Hz client tick
  and always hit its 32-tile cap (600 ticks x 32 = 19.2k uploads).
- Raising the tick cap to 128 uploaded 28-41k tiles but caused 0.4-1.5 s frame
  spikes (27 frames over 50 ms in 30 s) that did not show in any measured
  AtlasStream timer; the likely cause is a burst of uploads backing up the
  driver. Uploading a few tiles every frame (6 per frame, 1.5 ms) plus 16 per
  tick gave 37.9k uploads, 157 FPS avg, max frame 43.9 ms and no frames over
  50 ms.
- The tile build pool is now half the logical cores (4 to 8).
- `/atlasstream perf` also reports tile upload time, budget hits and waiting
  tiles, and slow-frame lines include tile upload time.

Still open: ~95 finished tiles wait on average, so uploads remain the cap.
Whether the player-visible lag spikes seen during play come from the mod is not
established; the final sample had none over 50 ms.

## Current evidence (completed measurements, for reference)

These are observations, not estimates of an 8 GiB laptop's peak:

- On the development RTX 5080, Optimum Realism R4.2.0 1024x loaded 1,982
  block sprites in about 6 seconds, stitched in about 30 ms, and finished
  mip generation about 50 seconds after stitching. The source block atlas was
  virtual; the log reports no full-size GPU texture was allocated for it.
- The cached reduced atlas was reported ready about 14 seconds after its
  rebuild began. The reported 169 seconds for build *and activation* included
  waiting for a world/Iris activation; it is not the build time alone.
- A later 30-s steady-state sample on the same machine showed GPU-wide usage
  of 12,220-12,452 MiB and Minecraft resident system RAM of 9,976-9,982 MiB.
  GPU usage includes the desktop and other processes. These are not loading
  peaks and do not establish the tester's bottleneck.
- Vanilla currently decodes sprite images into system RAM before the
  oversized-atlas stitching hook. Streaming after that point cannot by itself
  remove this initial CPU-memory cost.
- In an earlier 256x test, the CPU-side terrain simulation counted 15,405
  unique tiles under a tight distance rule versus roughly 3,025 slots in the
  768 MiB Iris tile cache. It counted whole sprites in sections, including
  potentially invisible surfaces. It is not a measurement of the actual
  visible working set and does not prove virtual terrain cannot fit.
- The Iris near-atlas budget is currently a soft limit. Enlarging its address
  space alone did not bound committed VRAM.

### Development flight sample, 2026-11-28

Optimum Realism R4.2.0 1024x, Kappa v5.4 T5, RTX 5080, 32-block
high-resolution distance, 8-block hysteresis, 32px low-atlas target and
4,096 MiB near-atlas budget; 30 seconds of flight:

- 36.4 FPS; frame timing average 13.60 ms, p95 22.37 ms, maximum 792.35 ms.
- Near-atlas refresh 1,269.7 ms, including 1,008.2 ms of slot pressure and
  580 evictions. Sprite start took 2,783.0 ms and finish/upload 3,326.8 ms.
- Near atlas: 574 resident, 564 waiting and 3,557.3 MiB committed. Of the
  resident slots, 183 were 1088x1088 and occupied 97% of resident slot area;
  563 waiting slots were 1088x1088.
- Virtual cache: 54,390 request events, of which 33,352 were blocked,
  including 12,158 blocked within 32 blocks. These are repeated request events,
  not unique visible tiles or a count of visible texture defects.
- After the sample, GPU-wide use was 11,833 MiB and Minecraft resident RAM
  was 19,735 MiB. These snapshots are not sampled peaks and GPU-wide use is
  not exclusively Minecraft.
- The same run's warm startup loaded sprites in 6.26 seconds and completed
  mip generation 51.28 seconds after stitching. The cached low atlas was
  reported ready about 12 seconds after its rebuild began.

### Development stationary sample, 2026-11-28

Same pack, shader and settings as the flight sample; 30 seconds stationary:

- 62.4 FPS; frame timing average 10.79 ms, p95 16.07 ms and maximum 25.25 ms.
- Near-atlas refresh 1,671.4 ms, including 1,398.5 ms of slot pressure;
  no evictions or sprite uploads occurred during the sample.
- Near atlas: 651 resident, 648 waiting and 3,948.9 MiB committed. The
  210 resident 1088x1088 slots occupied 97% of resident slot area; 621 of
  the waiting slots were 1088x1088.
- Virtual cache: 3,025 resident tiles, 773,643 KiB used of 773,643 KiB.
  During the sample, 47,193 request events were blocked, none within the
  32-block near distance. This does not measure visible misses.
- The old `/atlasstream vram` output included sparse PBR textures using their
  full virtual dimensions rather than committed pages. Its reported total is
  not a valid lower bound and must not be added to near-atlas committed memory.
  The diagnostic was updated to exclude sparse textures and to label the
  remaining registered-texture estimate as incomplete.

### Development warm reload, 2026-11-28

The same 1024x pack was reloaded with F3+T while already in the game. Sampling
was approximately once per second; values below are sampled peaks, not
guaranteed instantaneous peaks.

- Minecraft resident system RAM rose from about 17,520 MiB at reload start
  to 21,826 MiB during mip generation. Process private/committed memory
  peaked at 36,890 MiB; this is not the same as resident physical RAM.
- GPU-wide memory peaked at 12,277 MiB during the reload. This includes other
  applications and cannot be attributed entirely to Minecraft.
- Sprite loading took 10.04 seconds; mip generation completed 56.96 seconds
  after stitching. The source block atlas was virtual. The cached reduced
  atlas rebuild and activation took 15.17 seconds.
- This is a warm in-game reload, not a cold launch, and is not an 8 GiB
  laptop measurement. Reload can overlap old and new resources.
- Source inspection identified a separate GPU allocation candidate: vanilla
  creates GPU textures for individual animation frames when it constructs
  block-atlas animation states. The virtual atlas skips animation uploads,
  but still creates these states.

### Virtual animation allocation measurement, 2026-11-28

After restarting with the same 1024x pack, the virtual block atlas reported
44 animation states and 373 frame textures, estimated at 371 MiB of RGBA8
texture data including mip levels. The user reported that animations looked
normal. This is a texture-size estimate, not a measured reduction in GPU-wide
usage or loading peak; it excludes driver allocation overhead and temporary
staging buffers.

An experimental CPU-only virtual-block-atlas animation state can be enabled
with the JVM option `-Datlasstream.virtualCpuAnimation=true`. It retains
vanilla state ticking but skips frame textures and their staging uploads;
other atlases retain vanilla behavior. This is off by default. Compare
allocation and loading peaks, then verify animations, interpolation, reloads
and shader switching in game before enabling it by default.

With the experiment enabled, the development run reported the same 44 states
and zero frame textures; animations mostly looked normal. With the option
removed, a subsequent run again reported 373 textures and 371 MiB. The user
observed bright edges around campfire smoke with Kappa both with and without
the option, but not with Photon. This points away from the animation
experiment, though it does not rule out an existing AtlasStream interaction
with Kappa. Actual GPU-wide savings and reload behavior remain unmeasured.

In a subsequent test with the CPU-only option disabled, the user reported a
static Nether portal with Kappa but animation with shaders disabled. The
game then crashed with `OutOfMemoryError: Java heap space` after disabling
shaders and reloading resources. The configured heap limit was 10,816 MiB;
the log reported 9,782.9 MiB used during the reload. The crash reports do
not identify which allocations exhausted the heap. This is system memory,
not evidence of a VRAM exhaustion. The near-atlas diagnostic reported the
camera section's 13 recorded sprites resident before the switch.

### Portal freeze with Iris, resolved 2026-11-29

The Nether portal was frozen with Kappa. The animation diagnostics showed the
streamed, low-atlas and near-atlas frames all following vanilla, while the
virtual tiles holding the portal stayed on stale frames. Bisecting through
jars (`46ad532` works, `ed340df` frozen, then within the virtual-cache branch
`80205d4`, `664d8ad` and `b8dde95` work, `c9edd35` frozen) located the change
to the commit enabling final POM sampling, which makes Kappa's terrain albedo
read come from the virtual tile cache. Under Iris those tiles are not
refreshed for animation. Tiles containing animated sprites are now kept out of
the cache while an Iris pack is active, so those sprites read the animated
atlas. The shaders-off tile refresh path is unchanged.

### Loading time after parallel mip generation, 2026-11-29

Same pack, RTX 5080, Kappa, 10,816 MiB heap. Vanilla generates every sprite's
mip chain on one thread; it now runs across the common pool with identical
output (`b15de21`).

- Mip generation: 50.1 s before, 10.0 s after (1,982 sprites).
- Sprite load 4.9 s, stitch 70 ms. A warm reload took about 28 s from start to
  ready, against roughly 100 s before.
- The logged "Reduced atlas build and activation" time includes activation
  being parked until the Iris pipeline exists (world join), so it overstates
  load cost. After join, near-atlas creation and activation took about 2 s.
- Cold low-atlas build (no disk cache) took 15.0 s: sprites and mips 7.1 s,
  then PBR reduction finished at 14.9 s, so it sets the pace. Disk cache write
  took 73 ms. Heap stayed at 2.1-3.4 GiB of 10.6 GiB. A warm build (cache hit)
  took about 13 s, so the cache saves little.
- Loading RAM is not the constraint on this machine; the remaining loading
  cost is the PBR reduction (about 8 s beyond the albedo work). It was not
  optimized yet. Peak RAM during mip generation was not sampled.

### Near atlas: overlap and mip tiering, 2026-11-29

Near atlas held 3.5-3.9 GiB at the 4096 MiB budget (about 98% 1088x1088 slots).

- `highResolutionCacheMiB` is a soft limit: a 2048 MiB run committed 2.7 GiB,
  and nearby textures were blurry. Shrinking the budget is not a fix.
- Near atlas and virtual cache overlap by about 100-400 MiB depending on the
  scene, mostly item frames, held items and CTM sprites, not terrain. Not the
  big lever. The cache cannot absorb near terrain (one full sprite is about 81
  tiles of 3,025).
- Mip tiering (`-Datlasstream.nearMipTiering=true`, off by default): far sprites
  keep only coarser mip levels committed, no shader or PBR change. Fine levels
  load back when a sprite comes close. Distance thresholds (mip0 < 12 blocks,
  mip1 < 20) are scaled by sprite size, since a 16px sprite needs mip 0 out to
  about 48 blocks. Without the scaling, vanilla 16px blocks drew black.
- Result, same route: near committed 3.8 GiB to 1.86 GiB, flying 35.5 FPS vs
  36.4, no visual problems on 1024px or vanilla blocks.
- A 32768 atlas without tiering spilled VRAM into system RAM (1 FPS): committed
  memory has no hard cap. Slot count is now the limit (234 sprites waiting, 537
  evictions in 30 s, 1.0 s hitch).
- Larger atlases do not help: 32768 filled up and spilled to system RAM, and
  24576 with tiering ran at 20 FPS (265 large slots, still full). Keep 16384.
- Slot scaling (replaces mip tiering, on by default; `-Datlasstream.nearSlotScaling=false`
  turns it off, `nearMipTiering` is accepted as the old name): far sprites take a
  1/2 (beyond 8 blocks) or 1/4 (beyond 14) size slot with their own mip chain, and
  the remap entry carries the shift. `-Datlasstream.nearMaxShift=0|1|2` caps it.
- Bugs found in testing: shrinking in place also freed the whole old slot, so other
  sprites overwrote live ones (wrong textures, flashing); moves never freed the old
  slot. Fragmentation kept whole 1088 slots from returning until a shrinking sprite
  moved to a small free slot instead of shrinking in place.
- Result at maxShift 2: 1452 resident (was 1376), 4 waiting (was 23), overflows
  199 (was 971), near committed 2.16 GiB (2.56 GiB before the fixes), no rescale
  errors. maxShift 1 filled the atlas (17 waiting). Not yet measured: FPS.
- Thresholds lowered from 12/20 to 8/14 blocks (default): near committed 2803 to
  2283 MiB in the same spot, no visible blur or shimmer. One block got slightly
  lighter at a transition (not yet investigated).
- The blurry poplar blocks were a low-resolution texture in the pack, as intended.
- Pinned: far normal/specular could use a default instead of stored detail (about
  500-600 MiB), but all three layers share one remapped UV, so it needs a shader
  change and alters PBR at range.
- A 1/8 tier (`nearMip2Blocks`, beyond 28 blocks) was added; the remap entry gained
  a 13th row bit. Packed mud brightening at transitions is vanilla mip behavior
  (stored mip averages rise about 1-2 per level), not a bug.
- Total VRAM accounting (javaw 8.9 GiB on the 5080): near atlas about 2.0 GiB,
  virtual cache 0.75, animation frames 0.37, ordinary textures 0.57, and about
  5 GiB not visible to the mod (shader targets, shadow maps, Sodium). About 1.4 GiB
  of the near atlas is full-size sprites within 4 blocks that cannot shrink.
- Near atlas budget is now the smaller of `highResolutionCacheMiB` and 25% of GPU
  memory (`vramBudgetFraction`; NVIDIA detection, `-Datlasstream.vramMiB` overrides
  it for testing). Over budget, the distance thresholds scale down to x0.30.
  `/atlasstream cache` reports budget, GPU size and the threshold scale.
- Iris virtual cache default cut from 768 to 256 MiB (`irisVirtualCacheMiB`): no
  visible blur; most of its tiles duplicated near-resident sprites. javaw 8.9 to
  7.1 GiB with both changes, simulating an 8 GiB card.
- POM is the main FPS swing (13-60): off or self shadow off is much smoother.
  The mod only rewrites POM texture samples, so a distance cutoff would mean
  patching each pack's own parallax code. Not attempted.
- Not verified on a real 8 GiB GPU.
- Correction: the runs above used `-Datlasstream.vramMiB=8192 -Datlasstream.vramBudgetFraction=0.15`
  (a 1228 MiB budget, stricter than the 25% default). With only `vramMiB=8192`
  (2048 MiB budget, what an 8 GiB NVIDIA card would auto-detect), the same fly-out
  gave near committed 1759 MiB (86% of budget, thresholds settled at x0.63), 1266
  resident sprites, 0 waiting, 5 overflows. So the default budget holds without
  sitting at the x0.30 floor. javaw for this run was 6.1 GiB dedicated (10.3 GiB
  whole machine), about 60 FPS standing still.
- Shadow pass on the low atlas (experiment, since removed): 46.2 to 47.4 FPS, avg 16.81 to 16.33 ms, within noise. Both runs had a large one-off frame spike (1.6 s and 0.95 s), cause
  not identified.

## 1. Establish comparable baselines

1. Record the build and game/mod versions, GPU and driver, physical system
   RAM, Java heap setting, pack stack, shaderpack and render settings.
2. Measure both a cold start and a warm start using the same profile settings.
   Use a separate clean cache/profile for the cold run; do not delete the
   user's existing cache. Record when loading begins, when the menu is usable,
   when a world is usable and when nearby detail settles.
3. Sample GPU-wide usage and Minecraft's resident and private/committed system
   memory throughout loading, recording the peak and the sampling interval.
   Record other running GPU applications. Where available, record per-process
   GPU memory too, and distinguish it from GPU-wide usage.
4. In the same world, use `/atlasstream vram`, `/atlasstream cache` and
   `/atlasstream perf start`. The perf sample stops automatically after
   30 seconds. Save the complete report for both a stationary view and a
   repeatable flight at the same distance and settings.
5. Record visual results for terrain, cutout and translucent surfaces, PBR,
   animated textures, held/dropped items, inventory icons and particles.
   Capture missing or low-resolution textures and how long they persist.
6. Repeat on the 8 GiB laptop when its log and hardware details are available.
   A successful run on the 5080 does not establish laptop compatibility.

**Exit:** comparable cold/warm timing and peak-memory data exist, including
whether the white progress screen is blocked by image loading, mip generation,
upload or another subsystem. The 5080 steady-state sample above is only a
partial baseline.

## 2. Bound and accelerate pack loading

Trace sprite source discovery, metadata, decoding, stitching, mip generation,
low-atlas construction and upload. Design an earlier block-atlas interception
that maintains the original sprite dimensions and UV/layout contract while
processing a bounded number of images at a time.

- Preserve resource-pack precedence, mod-provided resources, frame sizes,
  animation sequences, alpha/mipmap behavior and reload cancellation.
- Produce and retain reduced representations only where needed. Keep
  full-resolution sources accessible from the resource manager or a bounded
  disk cache so high-resolution tiles can be rebuilt on demand.
- Bound decoded images, generated mip data and in-flight work in **system
  RAM**; release temporary native images promptly. Avoid simultaneous
  unbounded decoding merely to improve throughput.
- Do not assume a PNG can be decoded at reduced resolution without reading
  its full source, or that all sprite sources are ordinary pack files.
- Keep PBR source textures unchanged. Handle albedo, normal and specular
  according to their existing distinct filtering and lifecycle requirements.
- Do not regress non-virtual atlases, Sodium-off behavior or fallback paths.
  Surface decode failures and provide a usable fallback where possible.

Add focused tests for pack overrides, animations, transparency, cancellation
and bounded work. Compare cold and warm runs with step 1, including peak RAM
and GPU memory. The change passes only if the intended peak falls and the
required visuals remain correct; report any loading-time tradeoff.

## 3. Prove a bounded Iris virtual-terrain path

Keep the near atlas as the default. Add an opt-in terrain-albedo experiment
that uses the existing virtual tile/page-table infrastructure without
changing shaderpack source. Account for all cache surfaces and metadata in
the allocation budget.

- Measure resident tiles, requested mip levels, misses, blocked requests,
  evictions and fallback duration by distance. Distinguish unique working-set
  snapshots from cumulative request counts or 30-s unions.
- Determine whether CPU estimates are sufficient; investigate GPU feedback
  only if needed. Avoid blocking readbacks and measure their cost.
- On a miss, investigate sampling the nearest resident coarser mip before
  using the low atlas. Test mip transitions, tile edges, filtering,
  transparency and anisotropy.
- Test PBR alignment and quality, shadows, animated textures and reloads with
  multiple shaderpacks. Do not assume a mip chosen from distance alone is
  correct for every view or shader.
- Compare stationary and fast-flight runs against the same near-atlas
  baseline. The experiment must demonstrate bounded allocation, fewer visible
  misses and comparable or better FPS before becoming the default.

## 4. Enforce an AtlasStream GPU budget

Account for all AtlasStream-owned textures, including near-atlas committed
pages, the tile cache's albedo/normal/specular surfaces, low atlas, page
table and remap/metadata textures. Define budgets and headroom based on
measured device conditions rather than assigning all 8 GiB to the mod.

Enforce limits *before* admitting new work, including uploads and in-flight
reservations. When capacity is unavailable, preserve valid existing
residency, prioritize needed tiles, use a visible fallback and expose
pressure in diagnostics. Test budget changes, reloads, shared pages,
oversized sprites and cleanup. System-wide GPU usage remains subject to other
applications; if insufficient headroom exists, report that explicitly.

## 5. Retire near-atlas uses incrementally

Replace terrain first only after step 3 passes. Retain the near atlas for
consumers that still require it, and track its remaining allocations so that
running both caches is not mistaken for a VRAM saving. Test held and dropped
blocks, GUI icons, particles, screen effects and entities separately before
changing each path. Remove an allocation only when no remaining consumer
needs it and reload/shader-switch behavior is verified.

## 6. Final acceptance on the target laptop

- Both cold and warm 1024x loads finish, with measured peak GPU and system
  memory. In the recorded test, GPU-wide usage stays below the 8 GiB device
  capacity with headroom; note that external allocations cannot be guaranteed.
- AtlasStream allocations remain within their configured limit throughout
  loading, activation, flight and reload. Log actual peak and fallback counts.
- Record loading-time and FPS comparisons against the step 1 baseline under
  the same conditions. No unexplained regression is accepted.
- Verify nearby terrain detail, PBR, cutout/translucent surfaces, shadows,
  animation, items, icons and particles; report any visible fallback and its
  duration. No missing or black textures are acceptable.
- Repeat with an additional supported shaderpack and without shaders. Preserve
  the logs and exact settings needed to reproduce failures.
