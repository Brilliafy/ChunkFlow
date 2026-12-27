# ChunkFlow

**WARNING: HARD MUTUAL DEPENDENCY, EXCLUSIVE TARGET & EXPERIMENTAL DISCLAIMER**

*Project status: indefinite hiatus (no longer actively maintained, though all previously reported chunk/dimension corruption issues are resolved and performance is solid).*

All three Flow mods MUST be installed together. Removing any one stops startup:
- **[ChunkFlow](https://github.com/Brilliafy/ChunkFlow)** (`chunkflow`) **REQUIRES** both **[OTG-Flow](https://github.com/Brilliafy/OTG-Flow)** (`openterraingenerator`) and **[WorldFlow](https://github.com/Brilliafy/WorldFlow)** (`worldflow`).
- **[OTG-Flow](https://github.com/Brilliafy/OTG-Flow)** and **[WorldFlow](https://github.com/Brilliafy/WorldFlow)** both **REQUIRE** **ChunkFlow** (stock `OpenTerrainGenerator 9.7` is rejected at startup).
- Enforced directly in the JARs via acyclic Forge `required-after` ordering (`openterraingenerator` -> `chunkflow` -> `worldflow`) plus runtime `MissingModsException` checks in `FMLPreInitializationEvent`.

**Made EXCLUSIVELY for `RLCraft Dregora v1.2.0-beta-3.1`.**

**ALWAYS BACK UP YOUR WORLDS before installing or updating.** Tested across **Overworld, Nether, The End, Lost Cities, The Aether, and The Underneath**, but still **should be considered experimental**.

---

ChunkFlow rewrites how Minecraft 1.12.2 reads, compresses, saves, and prioritizes chunks on Cleanroom and Forge. Together with **[WorldFlow](https://github.com/Brilliafy/WorldFlow)** and **[OTG-Flow](https://github.com/Brilliafy/OTG-Flow)**, it powers end-to-end multi-core chunk generation and disk I/O across Overworld, Nether, The End, The Aether, The Underneath, and Lost Cities.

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

Verified with `RegionTorture` (8 worker threads, 32,000 random reads across real `.mca` files) and the shared `model_check.py` suite (**79 / 79 pass**):

| Metric | Vanilla / Standard Forge | ChunkFlow 1.0.1 | Improvement |
| :--- | :--- | :--- | :--- |
| **Region read throughput** | ~91,650 reads/sec | **~268,784 reads/sec** | **2.93x faster (+193%)** |
| **High-concurrency same-file reads** | Serialized monitor lock | Fully parallel (`pread64`) | **Up to 5.9x faster** |
| **Concurrent writer integrity** | Cursor contention risk | `StampedLock`, 0 torn reads | **100% integrity** |
| **Zlib & BAOS allocations** | Fresh objects per chunk | Pooled `ThreadLocal` + exact copy | **Near-zero churn (~1.3 GB saved)** |
| **Cache overflow behavior** | Wipes all 256 open files | Idle-only LRU trimming | **Zero cache thrashing** |

## Requirements, Commands, and Compatibility

Requires Minecraft `1.12.2`, Cleanroom `0.6.x+` or Forge `14.23.5.2864+`, MixinBooter `10.2+` (Java 8 through 25), and **all three jars installed together**:
- `chunkflow-1.0.1.jar`
- `worldflow-1.0.3.jar` ([WorldFlow](https://github.com/Brilliafy/WorldFlow))
- `OTG-Flow-1.12.2-v9.7.1V.jar` ([OTG-Flow](https://github.com/Brilliafy/OTG-Flow))

Use `/chunkflow` (aliases `/chunkpipe`, `/cpipeline`) for `stats`, `threads`, `toggle`, `region`, `directional`, and `reload`. Licensed under **GPL-3.0**. Source and issue tracker on [GitHub](https://github.com/Brilliafy/ChunkFlow).
