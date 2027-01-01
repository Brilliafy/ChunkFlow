# Changelog

All notable changes to **ChunkFlow** are documented here. This project follows [Keep a Changelog](https://keepachangelog.com/en/1.0.0/) and [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.0.3] - High-Core-Count TOCTOU & Cache Queue Deduplication (2027-01-01)

### Fixed
- `RegionFileMixin.chunkflow$channel()`: snapshot `this.dataFile` into a local before calling `getChannel()` to prevent a TOCTOU `NullPointerException` when `chunkflow$maybeClosePhysical` closes and nulls `this.dataFile` concurrently.
- `RegionFileCacheHelper`: deduplicated `CACHE_ORDER` with `CACHE_ORDER_SET` (`ConcurrentHashMap.newKeySet()`) via `enqueueCacheOrder` so busy region files under high thread counts (e.g. 16 threads) no longer bloat the FIFO trim queue unboundedly.

### Changed
- Bumped version from `1.0.2` to `1.0.3` (`chunkflow-1.0.3.jar`) and updated companion jar references to `worldflow-1.0.5.jar` and `OTG-Flow-1.12.2-v9.7.3V.jar`.

## [1.0.2] - Final Hiatus Release & Version Bump (2026-12-27)

### Changed
- Bumped version from `1.0.1` to `1.0.2` (`chunkflow-1.0.2.jar`) and updated companion jar references to `worldflow-1.0.4.jar` and `OTG-Flow-1.12.2-v9.7.2V.jar` to avoid conflicts with prior releases.
- Enforced mutual hard dependencies with `OTG-Flow` and `WorldFlow` (`required-after:openterraingenerator` + `preInit` `MissingModsException` check for `worldflow` and `OTGFlow.isFlowEdition()`).
- Restored full pretty `curseforge.md` layout and updated `README.md` (`79 / 79` `model_check.py`, Forge `14.23.5.2864+`, indefinite hiatus status, exclusive `RLCraft Dregora v1.2.0-beta-3.1` target, backup/experimental disclaimer).

## [1.0.1] - Performance & Async Save Update (2026-12-26)

### Added
- **Async Save NBT Pool (`ChunkIOExecutorHelper`)**: Bounded `ChunkFlow-SaveNBT` thread pool (`LinkedBlockingQueue<>(512)` with `CallerRunsPolicy`), auto-sized to `min(16, cores/2)` with configurable `saveNbtThreads`, cleanly drained and shut down in `serverStopping()`.
- **Configurable Save Compression (`FastZlibPool`)**: Added `compressionLevel` (default `1` = `BEST_SPEED`) and reused `REUSABLE_BAOS` with exact-sized `System.arraycopy`, removing ~1.3 GB of oversized `ByteArrayOutputStream` churn.
- **Zero-Alloc Read/Write Scratch Buffers**: Added `ThreadLocal<ByteBuffer> SECTOR_WRITE_BUF` (up to 256 KiB, trailing-only zero-pad) in `RegionFileMixin` and `ThreadLocal<byte[]> PAYLOAD_SCRATCH` (up to 256 KiB) strictly on the fast `compression == 2` read path in `RegionChunkReader`.
- **Batched 8 KiB Region Header Flushes**: Coalesces header updates with read-after-write consistency (3 flushes vs 80 syscalls in modeled bursts).
- **Server-Side Velocity Derivation**: `DirectionalChunkHelper` derives player velocity from position deltas when client motion fields are stale.
- **Direct Metrics & Hygiene**: Added `ChunkFlowMetrics`, `ChunkIOProviderMixin`, direct `tasks.entrySet()` tick iteration in `ChunkIOExecutorMixin` (no `ArrayList` copy), and cached `REGIONS_BY_FILE` reflection lookup in `RegionFileCacheHelper`.

### Fixed
- **Cleanroom Singleplayer Initialization**: Lazy initialization for `@Unique` mixin fields (`lease`, `lock`, `channel`, `EMPTY`, and self-heal depth counter) to avoid CleanMix constructor-merge NPEs.
- **Cache Trimmer Visibility**: Published `chunkflow$lastAccess` before exposing a `RegionFile` in the cache map.
- **Silent Wait Catch**: Replaced silent wait catch in `RegionFileCacheHelper` with a warning log.

## [1.0.0] - 2026-10-24

### Added
- Lock-free positional region I/O via `FileChannel.read(ByteBuffer, long)` (`pread64` / overlapped I/O) and 2 MiB thread-local direct buffers.
- Optimistic `StampedLock` offset-table reads and exclusive write stamps during sector reallocation.
- Atomic CAS reader leases (`RegionFileLease`) and self-healing file re-open on eviction races.
- Pooled `Inflater`/`Deflater` decompression (`FastZlibPool`) with strict `EOFException` truncation validation.
- Velocity-projected directional chunk cone with TimSort-safe `DirectionalScore`.
- Idle-only LRU `RegionFileCache` trimming with default 512 open files (configurable 64 to 4,096).
- Standalone `RegionTorture.java` stress suite and `/chunkflow` (`/chunkpipe`, `/cpipeline`) command suite.
