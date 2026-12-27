> [!WARNING]
> ### HARD MUTUAL DEPENDENCY, EXCLUSIVE TARGET & EXPERIMENTAL DISCLAIMER
> **Project status: indefinite hiatus** (no longer actively maintained, though all previously reported chunk/dimension corruption issues are resolved and performance is solid).
>
> **All three Flow mods MUST be installed together — removing any one prevents startup.**
> - **[ChunkFlow](https://github.com/Brilliafy/ChunkFlow)** (`chunkflow`) **REQUIRES** both **[OTG-Flow](https://github.com/Brilliafy/OTG-Flow)** (`openterraingenerator`) and **[WorldFlow](https://github.com/Brilliafy/WorldFlow)** (`worldflow`).
> - **[OTG-Flow](https://github.com/Brilliafy/OTG-Flow)** and **[WorldFlow](https://github.com/Brilliafy/WorldFlow)** both **REQUIRE** **ChunkFlow** (and stock `OpenTerrainGenerator 9.7` is rejected at startup).
> - **Enforced in JAR:** Forge loads them in an acyclic DAG (`openterraingenerator` -> `chunkflow` -> `worldflow`) via `required-after`, and runtime `FMLPreInitializationEvent` checks fail cleanly via `MissingModsException` if any companion is missing.
>
> **Made EXCLUSIVELY for `RLCraft Dregora v1.2.0-beta-3.1`.**
>
> **ALWAYS BACK UP YOUR WORLDS before installing or updating.** Tested across **Overworld, Nether, The End, Lost Cities, The Aether, and The Underneath**, but still **should be considered experimental**.

<div align="center">

<table style="display: inline-table; border: 1px solid #10b981; border-radius: 8px; background-color: rgba(16, 185, 129, 0.08); padding: 8px 16px; margin: 12px auto;">
  <tr>
    <td style="vertical-align: middle; padding-right: 12px;">
      <a href="https://github.com/Brilliafy/WorldFlow">
        <img src="https://raw.githubusercontent.com/Brilliafy/WorldFlow/main/logo.png" width="36" height="36" alt="WorldFlow Logo" style="border-radius: 6px; vertical-align: middle;" />
      </a>
    </td>
    <td style="vertical-align: middle; text-align: left; font-size: 14px;">
      <b>Pair with <a href="https://github.com/Brilliafy/WorldFlow">WorldFlow</a> and <a href="https://github.com/Brilliafy/OTG-Flow">OTG-Flow</a></b> for full multi-core world generation across Overworld, Nether, End, Aether, Underneath, and Lost Cities.
    </td>
  </tr>
</table>

<br />

<img src="logo.png" alt="ChunkFlow Logo" width="128" height="128" />

# ChunkFlow

**Lock-Free Region I/O, Async Save NBT, Pooled Zlib & Directional Streaming for Minecraft 1.12.2**

[![Minecraft](https://img.shields.io/badge/Minecraft-1.12.2-blue.svg?style=flat-square&logo=minecraft)](https://minecraft.net/)
[![Platform](https://img.shields.io/badge/Platform-Cleanroom%20%7C%20Forge-orange.svg?style=flat-square)](https://github.com/CleanroomMC)
[![Version](https://img.shields.io/badge/Release-v1.0.1-brightgreen.svg?style=flat-square)](https://github.com/Brilliafy/ChunkFlow/releases)
[![License](https://img.shields.io/badge/License-GPL--3.0-blue.svg?style=flat-square)](LICENSE)
[![MixinBooter](https://img.shields.io/badge/Requires-MixinBooter%2010.2+-purple.svg?style=flat-square)](https://www.curseforge.com/minecraft/mc-mods/mixinbooter)
[![Speedup](https://img.shields.io/badge/I%2FO%20Speedup-Up%20to%205.9x-gold.svg?style=flat-square)](#benchmarks-and-torture-testing)

</div>

ChunkFlow re-engineers disk reading, region writing, chunk compression, and network send ordering for Minecraft 1.12.2 on Cleanroom and Forge. It removes the single-threaded Forge executor clamp, eliminates `synchronized(this)` contention on `.mca` files, offloads detached chunk save compression to a bounded background pool, slashes zlib and buffer allocation churn, and projects chunk send priority forward along each player's movement vector.

All previous concurrency and Cleanroom initialization issues are resolved, and ChunkFlow runs cleanly alongside [WorldFlow](https://github.com/Brilliafy/WorldFlow) and [OTG-Flow](https://github.com/Brilliafy/OTG-Flow) across Overworld, Nether, The End, The Aether, The Underneath, and Lost Cities with zero torn reads or region corruption.

## Why Vanilla and Forge I/O Bottleneck

In stock Minecraft 1.12.2 and Forge, loading and saving chunks hits five legacy bottlenecks at once. Forge's `ChunkIOExecutor` builds its pool with a core size of 1 and an unbounded queue, then clamps `adjustPoolSize(players)` to `max(1, players / 50)`, so even a 64-core server loads chunks through a single thread. Inside `RegionFile`, a shared `RandomAccessFile` pointer requires `synchronized(this)` across the entire file, forcing concurrent reads from the same `.mca` region into a single-file queue. `RegionFileCache` wipes and closes all 256 open files simultaneously the moment region #257 is touched, causing sudden disk thrashing. Every chunk read and save allocates fresh `Inflater`/`Deflater` objects and oversized buffers. Finally, pure radial distance sorting wastes bandwidth sending chunks behind fast-moving players while leaving void holes directly ahead.

## Architecture Comparison

```mermaid
flowchart TD
    subgraph Vanilla["Vanilla / Forge (Serialized)"]
        V1["Chunk Load / Save"] --> V2["ChunkIOExecutor (1 Thread Clamp)"]
        V2 --> V3["RegionFile synchronized Monitor"]
        V3 --> V4["RandomAccessFile seek + read/write"]
        V4 --> V5["Fresh Inflater / Deflater / BAOS"]
        V5 --> V6["Radial Send Order (Voids Ahead)"]
    end

    subgraph CF["ChunkFlow (Lock-Free Parallel)"]
        C1["Concurrent Load & Save Requests"] --> C2["ChunkIOExecutor (Multi-Core) & SaveNBT Pool (Bounded 512)"]
        C2 --> C3["StampedLock Optimistic Offset Table + Batched 8 KiB Header"]
        C3 --> C4["FileChannel Positional I/O (pread64 / Overlapped)"]
        C4 --> C5["Direct Buf + PAYLOAD_SCRATCH + SECTOR_WRITE_BUF + FastZlibPool"]
        C5 --> C6["Directional Velocity-Projected Send Cone"]
    end
```

## Subsystems and Optimizations

| Subsystem | What ChunkFlow Does | Impact |
| :--- | :--- | :--- |
| **Positional region reads (`RegionChunkReader`, `RegionFileMixin`)** | Replaces `RandomAccessFile` cursor locks with `FileChannel.read(ByteBuffer, long)` (`pread64` / overlapped I/O) into a 2 MiB thread-local direct buffer, parsing the 5-byte sector header in memory. | Multiple threads read distinct chunks from the same `.mca` concurrently. |
| **Optimistic `StampedLock` offset reads** | Offset-table reads run optimistically without exclusive locking; writers acquire write stamps only during sector allocation and expansion. | Zero torn reads with near-zero lock overhead. |
| **Batched 8 KiB header flushes** | Coalesces region offset/timestamp header updates into batched 8 KiB flushes with read-after-write consistency (3 flushes vs 80 syscalls in modeled bursts). | Cuts filesystem metadata syscall overhead during heavy saves. |
| **Zero-alloc write and fast-read scratch buffers** | Reuses `ThreadLocal<ByteBuffer> SECTOR_WRITE_BUF` (up to 256 KiB, trailing-only zero-pad) and `ThreadLocal<byte[]> PAYLOAD_SCRATCH` (up to 256 KiB) strictly on the fast `compression == 2` path where `FastZlibPool.decompressChunk` copies out immediately. Fallback streams keep separate arrays. | Eliminates per-chunk read/write byte-array churn with zero stale data leakage. |
| **Pooled zlib and `BEST_SPEED` saves (`FastZlibPool`)** | Reuses thread-local `Inflater` and `Deflater` instances, defaults save compression to level `1` (`BEST_SPEED`, configurable `0` to `9`), enforces strict `EOFException` stream checks, and reuses `REUSABLE_BAOS` with exact-sized `System.arraycopy`. | Eliminates ~1.3 GB of oversized `ByteArrayOutputStream` churn on heavy save runs and cuts save CPU cost. |
| **Bounded `Async Save NBT` pool (`ChunkIOExecutorHelper`)** | Offloads NBT serialization and compression for detached chunks to `ChunkFlow-SaveNBT` (`min(16, cores/2)` auto threads, configurable via `saveNbtThreads`, `LinkedBlockingQueue<>(512)` with `CallerRunsPolicy`) without touching main-thread `ChunkDataEvent.Save` listeners. Cleanly shuts down on server stop. | Keeps chunk save bursts off the server tick thread without unbounded memory growth. |
| **Multi-core `ChunkIOExecutor`** | Expands Forge's loader pool (`cores - 1`, auto-capped at 4 for spindle safety, configurable up to 64), cancels `adjustPoolSize` throttling, iterates `tasks.entrySet()` directly without allocating `ArrayList` copies in `tick()`, and drains in-flight I/O on dimension unload and server stop. | True multi-core async chunk loading and zero tick allocation copy. |
| **Intelligent cache trimming & leases (`RegionFileCacheHelper`, `RegionFileLease`)** | Raises default open region cache from 256 to 512 (configurable 64 to 4,096) with idle-only LRU trimming, caches the `REGIONS_BY_FILE` reflection field, guards active reads via atomic CAS leases (`0 -> closed`), publishes `lastAccess` before map visibility, and transparently re-opens evicted files instead of returning false `null`. | Eliminates full-cache wipe freezes and prevents false-null chunk vanishing. |
| **Cleanroom lazy field initialization** | Lazily initializes mixin-owned `lease`, `lock`, `channel`, `EMPTY`, and self-heal depth counters on first access. | Prevents CleanMix constructor-merge NPEs in singleplayer and dedicated server runtimes. |
| **Directional velocity streaming (`DirectionalChunkHelper`, `DirectionalScore`)** | Biases `PlayerChunkMapEntry` ordering toward each player's heading using velocity vectors and server-side position-delta fallback (works for walking, Elytra, mounts, and modded flight). `DirectionalScore` is strictly monotonic, finite, and NaN-free for TimSort safety. | Eliminates flying into unrendered void borders during fast travel. |

## Benchmarks and Torture Testing

ChunkFlow ships with [`tools/RegionTorture.java`](tools/RegionTorture.java), a standalone harness that stress-tests concurrent positional reads, writer stamps, truncation checks, reader leases, zlib pooling, and `DirectionalScore` math without launching Minecraft.

| Metric | Vanilla / Standard Forge | ChunkFlow 1.0.1 | Improvement |
| :--- | :--- | :--- | :--- |
| **Region read throughput** | ~91,650 reads/sec | **~268,784 reads/sec** | **+193% (2.93x faster)** |
| **High-concurrency same-file reads** | Serialized behind RAF lock | Parallel (`pread64`) | **Up to 5.9x faster** |
| **Batched header flushes (model check)** | ~80 syscalls | **3 flushes** | Read-after-write verified |
| **Concurrent writer integrity** | Cursor contention risk | `StampedLock`, 0 torn reads | **100% data integrity** |
| **Zlib inflater/deflater churn** | 1 allocation per chunk | Pooled `ThreadLocal` + `REUSABLE_BAOS` | **Near-zero allocation** |
| **Cache eviction behavior** | Wipes all 256 files at once | Idle-only LRU trim past lease | **Zero cache thrashing** |
| **Fast-travel chunk ordering** | Static radial circles | Velocity-projected forward cone | **Eliminates void holes** |

*RegionTorture environment: Linux x86_64, 8 concurrent worker threads, 32,000 randomized chunk reads across real `.mca` sector layouts. ChunkFlow's exact-copy pooled compression, zero-padded `SECTOR_WRITE_BUF`, fast-path-only `PAYLOAD_SCRATCH`, and lease close/acquire liveness are also continuously verified inside the shared `model_check.py` suite (75 / 75 pass).*

## Installation and Compatibility

ChunkFlow requires Minecraft `1.12.2`, Cleanroom `0.6.x+` (recommended) or Forge `14.23.5.2847+`, and MixinBooter `10.2+` (Java 8 through 25 supported). Drop `chunkflow-1.0.1.jar` into `mods/`. It is fully server-side compatible (clients do not need it to join), though installing it on clients helps singleplayer and integrated servers.

ChunkFlow is fully compatible with **WorldFlow**, **OTG-Flow**, **Chunk-Pregenerator**, **SpongeForge**, **VintageFix**, **Alfheim**, **Actinium**, **Celeritas**, **OptiFine**, and standard modded dimensions (**Overworld**, **Nether**, **The End**, **The Aether**, **The Underneath**, and **Lost Cities**).

## In-Game Commands

Requires OP / permission level 2 (aliases: `/chunkpipe`, `/cpipeline`).

| Command | Purpose |
| :--- | :--- |
| `/chunkflow stats` | Live worker pool size, active threads, off-thread chunk loads, open region files, and zlib reuse stats |
| `/chunkflow threads <0\|n>` | Change worker thread count at runtime (`0` = automatic) |
| `/chunkflow toggle` | Enable or disable async chunk I/O parallelism live |
| `/chunkflow region stats \| toggle \| clear` | Inspect, toggle, or reset lock-free region I/O metrics |
| `/chunkflow directional stats \| toggle \| clear` | Inspect, toggle, or reset velocity-projected chunk ordering |
| `/chunkflow reload` | Hot-reload `config/chunkflow.cfg` |

## Configuration (`config/chunkflow.cfg`)

| Section | Key | Default | Description |
| :--- | :--- | :---: | :--- |
| **Async Chunk I/O** | `Enable` | `true` | Master toggle for multi-core `ChunkIOExecutor` |
| **Async Chunk I/O** | `I/O Threads` | `0` | Worker count (`0` = `cores - 1`, auto-capped at 4; max 64) |
| **Async Chunk I/O** | `Max Threads` / `Min Threads` | `8` / `2` | Bounds for automatic and player-scaled worker counts |
| **Async Chunk I/O** | `Scale With Players` | `false` | Dynamically scale workers between `Min` and `Max` |
| **Async Chunk I/O** | `Async Save NBT` | `true` | Offload detached chunk save NBT serialization/compression to `ChunkFlow-SaveNBT` |
| **Async Chunk I/O** | `Save NBT Threads` | `0` | Save pool size (`0` = auto: `min(16, cores/2)`) |
| **Region File I/O** | `Enable` | `true` | Master toggle for lock-free positional region I/O |
| **Region File I/O** | `Enable Zlib Pooling` | `true` | Reuse pooled `Inflater`/`Deflater` instances |
| **Region File I/O** | `Enable Fast Decompression` | `true` | Use fast custom decompression in `RegionFile#getChunkDataInputStream` |
| **Region File I/O** | `Max Cache Size` | `512` | Open region file cap before idle LRU trim (64 to 4,096; vanilla is 256) |
| **Region File I/O** | `Compression Level` | `1` | Zlib save level (`0`=none, `1`=`BEST_SPEED`, `6`=default, `9`=`BEST_COMPRESSION`) |
| **Directional Chunks** | `Enable Mod` | `true` | Enable velocity-projected chunk send ordering |
| **Directional Chunks** | `Velocity Bias Weight` | `0.6` | Forward cone bias factor (`0.1` to `0.9`) |
| **Directional Chunks** | `Min Velocity Threshold Sq` | `0.04` | Minimum speed squared (blocks/tick)^2 to activate directional bias |
| **Directional Chunks** | `Debug Logging` | `false` | Console logging for directional and pool resizing diagnostics |

## Building and Testing

Build with JDK 17, 21, or 25 (compiles to Java 8 bytecode):

```bash
git clone https://github.com/Brilliafy/ChunkFlow.git
cd ChunkFlow
./gradlew build --no-daemon
```

Output jar: `build/libs/chunkflow-1.0.1.jar`. Run the standalone stress suite after `./gradlew compileJava`:

```bash
mkdir -p /tmp/cftest
javac -cp build/classes/java/main -d /tmp/cftest tools/RegionTorture.java
java -cp build/classes/java/main:/tmp/cftest com.cleanroommc.chunkflow.torture.RegionTorture
```

## License

Developed by Brilliafy under the [GNU General Public License v3.0 (GPL-3.0)](LICENSE). See [CONTRIBUTING.md](CONTRIBUTING.md) for guidelines and [CHANGELOG.md](CHANGELOG.md) for release history.
