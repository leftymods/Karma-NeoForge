# Changelog

Karma NeoForge 1.21.1 fork. This file covers every change made since the first Karma commit
`0857a4bd6` (2026-12-15). Commit hashes refer to this repository.

## Unreleased

### POI lookups (`PoiManager`)
- `findClosest(...)`, `findClosestWithType(...)` and the filtered `findClosest(...)` now use a
  branch-and-bound scan: whole 16³ sections whose bounding box cannot beat the best match found so
  far are skipped without loading or scanning them. The returned position is still the nearest
  matching POI; only tie-breaking between equally distant records may differ.
- `getInChunk(...)` no longer creates a `SectionPos` object per vertical section
  (`SectionPos.asLong(...)`) and folds the `Optional` pipeline into the section stream.
- `getRandom(...)` uses reservoir sampling over matching records instead of copying every record
  into a list and shuffling it. The distribution over matching records is the same.
- `ensureLoadedAndValid(...)` is a plain loop instead of a stream of `Pair`/`SectionPos` objects;
  each chunk is still requested from the chunk source at most once.
- Public API is unchanged.

### Light task processing (`ThreadedLevelLightEngine`)
- Processed tasks are removed from the task list with one bulk `removeElements(...)` instead of
  `iterator.remove()` per task (which shifted the tail on every removal).
- `runUpdate()` uses the existing `taskPerBatch` field instead of a hard-coded `1000`.
- Light task names (used only in profiler/crash output) are only built when
  `-Dkarma.lightTaskNames=true` is set, avoiding per-task lambda and `NamedRunnable` allocations.
- Public API is unchanged.

### Client render-thread allocations
- `PoseStack.mulPose(Matrix4f)` reuses a scratch `Matrix3f` instead of allocating a new matrix for
  every orthonormal transform.
- `SectionOcclusionGraph` advanced-culling raycast works on primitive doubles and a reusable
  `MutableBlockPos` instead of allocating `Vec3`/`BlockPos` per step; a duplicated
  `sourceDirections` OR in `Node.addSourceDirection` was fixed.
- `ViewArea.repositionCamera(...)` hoists all loop invariants out of the vertical loop.
- Public API is unchanged.

### Fluid ticks (`FlowingFluid`)
- `getFlowing(int, boolean)` and `getSource(boolean)` cache canonical `FluidState` instances per fluid
  (validated against `getFlowing()`/`getSource()`), skipping repeated neighbour-table transitions
  and boxed property lookups on the spread path.
- `canPassThroughWall(...)` uses an allocation-free direct-mapped per-thread occlusion cache keyed
  by block-state identity and direction instead of allocating a `BlockStatePairKey` for the linked
  hash map; blocks with dynamic shapes still bypass the cache.
- `getSpread(...)`/`getSlopeDistance(...)` use explicit `get`/`put` instead of allocating
  `computeIfAbsent` lambdas, and reuse the block state already fetched instead of calling
  `Level.getFluidState(pos)` again.
- Public API, spread order/events and existing Lithium hooks are unchanged.

### Natural mob spawning (`NaturalSpawner`)
- `isRightDistanceToPlayerAndSpawnPoint(...)` computes the 24-block spawn check with primitive
  distance arithmetic and compares chunk coordinates directly instead of allocating `Vec3`/`ChunkPos`
  per candidate.
- `spawnCategoryForPosition(...)` resolves `getBiome(...)` once per spawn-selection attempt and
  passes the holder through the spawn checks, removing the duplicate biome lookup while still posting
  both `PotentialSpawns` events and preserving `RandomSource` order.
- Existing private method signatures are kept as overloads; the
  `addFreshEntityWithPassengers` call site and `isInNetherFortressBounds`/`spawnMobsForChunkGeneration`
  paths used by mod mixins are unchanged. Public API is unchanged.

### Work in progress (working tree)
- `GoalSelector`: flag bitmasks instead of `EnumSet` iteration (compiled, tests pass).
- `EntitySectionStorage`: merged section-id range (compiled, tests pass; `SectionPos.asLong`
  ordering is monotonic across the x sign boundary).
- `HopperBlockEntity` / `ZeroBitStorage`: working-tree edits kept as-is. The hopper direct-move
  helper was left out (it duplicates vanilla logic for a dubious lambda-allocation win); the
  `ZeroBitStorage` shared instances stay and the `Validate` rewrite stays dropped.

## 2026-12-16

### Chunk streaming, server ticking and scheduling
- `96dfe779a` Optimize chunk streaming, tick scheduling and resource loading for modded worlds:
  `ChunkMap`, `ServerChunkCache`, `ServerLevel`, `PlayerChunkSender`, `LevelTicks`, `PathFinder`,
  `IOWorker`, `RegionFile`/`RegionFileStorage`, `Explosion`, `Level`, `StateHolder`,
  `StateDefinition`, `ThreadingDetector`, plus client model/texture/sound paths.
- `efb598637` Reduce chunk memory use, smooth frame workloads and optimize server fluid ticks:
  `ChunkHolder`, `ServerChunkCache`, `ChunkAccess`, `LevelChunk`, `PalettedContainer`,
  `FlowingFluid`, `LevelChunkTicks`, `ProtoChunkTicks`, `ThreadingDetector`.
- `64ae327f7` Optimize high-chunk-count ticking, `PathFinder` and `Shapes`
  (`ChunkMap`, `ServerChunkCache`, `ServerLevel`, `PathFinder`, `Shapes`).
- `41c334432` Async empty `ProtoChunk` creation, lock-free `ThreadingDetector`, faster
  `PlayerChunkSender` streaming.
- `a8fa70ba7` Accelerate world creation prep and add an adaptive TPS stability guard
  (`MinecraftServer`, `ServerChunkCache`, `ServerLevel`, `ServerAdvancementManager`,
  `TagNetworkSerialization`, `GameRules`, `Climate`, `LevelTicks`).
- `014428b86` Move parallel chunk generation to `ChunkMap.applyStep` (fixes the
  BiomesWe'veGone Mixin crash) and compact `RecipeManager` error logs.
- `5aa9e2722` Fix the `OctahedralGroup.rotate` lazy-init race under parallel structure generation.

### Client rendering, frame pacing and loading
- `0e77ce010` 60+ FPS client frame pacing, 2 ms upload budget, adaptive `animateTick`/particles,
  worker priority (`Minecraft`, `ClientLevel`, `ParticleEngine`, `SectionRenderDispatcher`,
  `PlayerChunkSender`).
- `68a4e4a9a` Fix the native chunk mesh memory leak and optimize client chunk rendering
  (`LevelRenderer`, `SectionRenderDispatcher`).
- `01982bad5` Free `ModelBakery` caches after baking, parallelize mipmaps/model/loot loading,
  intern variant strings and `BitSet`s.
- `4450be2c7` Faster `LoadingOverlay`, parallel `SPAWN`/`SoundManager`.
- `2dc260aee` Keep `Collection.forEach` in `SpriteLoader.stitch` for quick_pack Mixin compatibility.

### Memory / RAM
- `a94b3ee7a` Reduce client/server RAM in `BakedQuad`, `SimpleBakedModel`, `ResourceLocation`.
- `4450be2c7` `DataLayer`, `ZeroBitStorage`, `PalettedContainer`, `LevelChunk`.
- `efb598637` `ChunkAccess`, `LevelChunk`, `PalettedContainer`.
- `bcacc16dd` BlockState cache deduplication.

### Loading, resources and language
- `bcacc16dd` Instant language switching, faster `PerlinNoise`.
- `01982bad5` Parallel model/mipmap/loot loading.
- `96dfe779a` `ParallelReload`, `ResourcePackLoader`, `PackMetadataReader`, `Pack`,
  `MultiPackResourceManager`, `SoundManager`, `ModelManager`, `MultiPartBakedModel`,
  `SpriteLoader`, `BakedQuad`.

### Entities, crafting and block states
- `0857a4bd6` First Karma batch: multithreaded chunk work, RAM, worldgen, crafting, GUI and
  entity optimizations (`Util`, `Minecraft`, `Font`, `GuiGraphics`, `ParticleEngine`,
  `RegistryDataLoader`, `ChunkMap`, `ServerChunkCache`, `PlayerChunkSender`, `TagLoader`,
  `Entity`, `LivingEntity`, `Ingredient`, `RecipeManager`, `Explosion`, `HopperBlockEntity`,
  `StateDefinition`, `StateHolder`, `ChunkStatusTasks`, `RegionFileStorage`, `ImprovedNoise`).
- `bcacc16dd` BlockState cache deduplication.
- `014428b86` `RecipeManager` log compaction.

### Fixes and compatibility
- `36741e36b` Fix `GameRules.NEXT_FAST_INDEX` static-init order before `RULE_DOFIRETICK`.
- `5aa9e2722` `OctahedralGroup.rotate` race.
- `014428b86` BiomesWe'veGone Mixin crash.
- `a94b3ee7a` `Explosion` local-variable table fix for Sable.
- `2dc260aee` quick_pack Mixin compatibility.
- `c53b19c82` `emi_loot` `ReloadableServerRegistries` Mixin fix.

### Crash handling
- `c53b19c82` `KarmaCrashScreen`: in-game crash recovery
  (`src/main/java/net/neoforged/neoforge/client/gui/KarmaCrashScreen.java`).

### Tests and infrastructure
- `96dfe779a` adds JUnit coverage: `BlockStateTransitionTest`, `ChunkGenerationSchedulerTest`,
  `ChunkReadTest`, `ModelIsolationTest`, `PackDiscoveryTest`, `ParallelReloadTest`,
  `PathFinderTest`, `RecipeReloadTest`, `ThreadingDetectorTest`, `TickBudgetTest`.
- `efb598637` adds `PaletteMemoryTest`.
- New loader-side classes: `ChunkGenerationScheduler`, `ParallelReload`, `PackMetadataReader`.
