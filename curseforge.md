# ChunkFlow

**Lock-Free Region I/O, Async Save NBT, Pooled Zlib & Directional Chunk Streaming for Minecraft 1.12.2**

ChunkFlow rewrites how Minecraft 1.12.2 reads, compresses, saves, and prioritizes chunks on Cleanroom and Forge. Pair it with **[WorldFlow](https://www.curseforge.com/minecraft/mc-mods/worldflow)** and **[OTG-Flow](https://github.com/Brilliafy/OTG-Flow)** for end-to-end multi-core chunk generation and disk I/O across Overworld, Nether, The End, The Aether, The Underneath, and Lost Cities.

## What ChunkFlow Improves

| Feature | How It Works |
| :--- | :--- |
| **Lock-free positional `.mca` reads** | Replaces synchronized `RandomAccessFile` cursors with `FileChannel.read(ByteBuffer, long)` (`pread64` / overlapped I/O) and 2 MiB thread-local direct buffers so multiple threads read the same region file concurrently. |
| **Optimistic `StampedLock` + atomic leases** | Non-blocking offset reads backed by `RegionFileLease` CAS guards and self-healing reopen on eviction races, preventing torn reads and false-null missing chunks. |
| **Batched 8 KiB header flushes** | Coalesces region offset and timestamp updates with read-after-write consistency (3 flushes vs 80 syscalls in modeled bursts). |
| **Bounded `Async Save NBT` pool** | Offloads detached chunk save NBT serialization and compression to `ChunkFlow-SaveNBT` (`min(16, cores/2)` auto threads, bounded queue of 512 with `CallerRunsPolicy`). |
| **Pooled zlib & zero-alloc buffers** | Reuses `Inflater`/`Deflater` pools, `REUSABLE_BAOS` with exact-size copying, `SECTOR_WRITE_BUF` (trailing-only zero-pad), and fast-path `PAYLOAD_SCRATCH`. Default save compression level is `1` (`BEST_SPEED`). |
| **Multi-core `ChunkIOExecutor`** | Removes Forge's 1-thread async clamp and `adjustPoolSize` throttle, iterates `tasks.entrySet()` directly on tick without list copies, and drains tasks cleanly on unload/stop. |
| **Smart LRU region cache** | Raises default open region files from 256 to 512 (64 to 4,096) with idle-only eviction instead of vanilla's full-cache wipe. |
| **Velocity-projected directional cone** | Uses player heading and server-side position deltas (walking, Elytra, mounts, modded flight) with TimSort-safe `DirectionalScore` math to stream chunks ahead first. |

## Measured Performance

Verified with `RegionTorture` (8 worker threads, 32,000 random reads across real `.mca` files) and the shared `model_check.py` suite (75 / 75 pass):

| Metric | Vanilla / Standard Forge | ChunkFlow 1.0.1 | Improvement |
| :--- | :--- | :--- | :--- |
| **Region read throughput** | ~91,650 reads/sec | **~268,784 reads/sec** | **2.93x faster (+193%)** |
| **High-concurrency same-file reads** | Serialized monitor lock | Fully parallel (`pread64`) | **Up to 5.9x faster** |
| **Concurrent writer integrity** | Cursor contention risk | `StampedLock`, 0 torn reads | **100% integrity** |
| **Zlib & BAOS allocations** | Fresh objects per chunk | Pooled `ThreadLocal` + exact copy | **Near-zero churn (~1.3 GB saved)** |
| **Cache overflow behavior** | Wipes all 256 open files | Idle-only LRU trimming | **Zero cache thrashing** |

## Requirements, Commands, and Compatibility

Requires Minecraft `1.12.2`, Cleanroom `0.6.x+` or Forge `14.23.5.2847+`, and MixinBooter `10.2+` (Java 8 through 25). Fully server-side compatible (clients do not need it to join). Use `/chunkflow` (aliases `/chunkpipe`, `/cpipeline`) for `stats`, `threads`, `toggle`, `region`, `directional`, and `reload`. Compatible with **WorldFlow**, **OTG-Flow**, **Chunk-Pregenerator**, **SpongeForge**, **VintageFix**, **Alfheim**, **Actinium**, **Celeritas**, and **OptiFine**.

Licensed under **GPL-3.0**. Source and issue tracker on [GitHub](https://github.com/Brilliafy/ChunkFlow).
