> **⚠️ WARNING: UNMAINTAINED / HARD MUTUAL DEPENDENCY / EXPERIMENTAL**
>
> **Project status: indefinite hiatus.** This project is no longer actively maintained. No further updates, feature additions, or bug fixes are planned, and the repository is archived and read-only. Anyone is welcome to fork it under the terms of GPL-3.0. All previously reported chunk and dimension corruption issues are resolved, and performance is solid.
>
> **All three Flow mods MUST be installed together (removing any one prevents startup):**
> - **ChunkFlow** (`chunkflow`) requires both **[OTG-Flow](https://www.curseforge.com/minecraft/mc-mods/openterraingenerator-flow-edition)** (`openterraingenerator`) and **[WorldFlow](https://www.curseforge.com/minecraft/mc-mods/worldflow)** (`worldflow`).
> - **OTG-Flow** and **WorldFlow** both require **ChunkFlow**. Stock `OpenTerrainGenerator 9.7` is rejected at startup.
> - Enforced directly in the JARs via acyclic Forge `required-after` ordering (`openterraingenerator` -> `chunkflow` -> `worldflow`) plus runtime `MissingModsException` checks in `FMLPreInitializationEvent`.
>
> **Made EXCLUSIVELY for `RLCraft Dregora v1.2.0-beta-3.1`.**
>
> **ALWAYS BACK UP YOUR WORLDS before installing or updating.** Tested across **Overworld, Nether, The End, Lost Cities, The Aether, and The Underneath**, but it should still be considered **experimental**.

---

<div align="center">
  <table style="display: inline-table; border: 1px solid #10b981; border-radius: 8px; background-color: rgba(16, 185, 129, 0.08); padding: 8px 16px; margin: 12px auto;">
    <tr>
      <td style="vertical-align: middle; padding-right: 12px;">
        <a href="https://www.curseforge.com/minecraft/mc-mods/worldflow">
          <img src="https://raw.githubusercontent.com/Brilliafy/WorldFlow/main/logo.png" width="36" height="36" alt="WorldFlow Logo" style="border-radius: 6px; vertical-align: middle;" />
        </a>
      </td>
      <td style="vertical-align: middle; text-align: left; font-size: 14px;">
        🌍 <b>Required Suite:</b> Install together with <b><a href="https://www.curseforge.com/minecraft/mc-mods/worldflow">WorldFlow</a></b> and <b><a href="https://www.curseforge.com/minecraft/mc-mods/openterraingenerator-flow-edition">OTG-Flow</a></b> for full multi-core world generation and lock-free chunk I/O!
      </td>
    </tr>
  </table>
</div>

# ChunkFlow

**Next-Generation Chunk I/O, Async Save NBT, Pooled Zlib & Directional Streaming for Minecraft 1.12.2**

---

## 🚀 What is ChunkFlow?

ChunkFlow is a high-performance optimization mod for Minecraft 1.12.2 (running on Cleanroom or Minecraft Forge) that rewrites how the game reads, decompresses, saves, and streams chunks.

Ever flown an Elytra or ridden a high-speed mount only to slam into unrendered, invisible chunk borders? Ever noticed server tick lag spikes whenever players explore existing terrain or unload chunks in bulk?

That happens because Minecraft 1.12.2 still relies on single-threaded I/O pools, synchronized region file locks, and heavy per-chunk allocations designed over a decade ago. ChunkFlow replaces that pipeline, delivering **2.93x to 5.9x faster chunk read throughput** while cutting save syscalls and allocation churn to near zero.

---

## ⚡ The Problems ChunkFlow Solves

- **The 1-Thread Async Bottleneck:** Forge's `ChunkIOExecutor` hardcodes a core pool size of 1 thread with an unbounded queue and clamps `adjustPoolSize` to `max(1, players / 50)`. Even a 64-core server ends up bottlenecked behind a single loader thread.
- **Region File Serialization:** Vanilla uses a shared `RandomAccessFile` cursor and locks the entire `.mca` file with `synchronized(this)`, forcing concurrent reads from the same region into a single-file queue.
- **Catastrophic Cache Wipes:** When vanilla's region file cache reaches 256 open files, it purges and closes all 256 files at once, causing brutal disk spikes and server freezes.
- **Main-Thread Save Spikes & Syscall Storms:** Vanilla compresses and writes chunk NBT on the server tick thread and flushes header metadata repeatedly.
- **Fast-Travel "Void Flight" Syndrome:** Vanilla prioritizes chunk sending in radial circles around player coordinates, wasting bandwidth behind fast-moving players rather than sending the chunks directly ahead.
- **Garbage Churn:** Vanilla allocates fresh `Inflater`, `Deflater`, and oversized byte buffers for every chunk read and save, creating GC micro-stutters.

---

## 🌟 Key Features

- **🚀 Lock-Free Positional Region I/O:** Replaces synchronized `RandomAccessFile` cursors with non-blocking `FileChannel.read(ByteBuffer, long)` (`pread64` on Linux, overlapped I/O on Windows) and 2 MiB thread-local direct buffers. Multiple threads read distinct chunks from the same `.mca` file concurrently.
- **🔒 Optimistic `StampedLock` & Batched Headers:** Offset-table reads run optimistically without exclusive locking; writers hold exclusive write stamps only during sector allocation and expansion. Header offset and timestamp updates are coalesced into batched 8 KiB flushes with read-after-write consistency.
- **🧵 Multi-Core `ChunkIOExecutor`:** Expands Forge's loader pool across available cores (`cores - 1`, auto-capped at 4 for spindle safety, configurable up to 64), removes the `adjustPoolSize` clamp, iterates `tasks.entrySet()` directly on tick without list copies, and drains in-flight I/O cleanly on dimension unload and server stop.
- **💾 Bounded `Async Save NBT` Pool:** Offloads detached chunk NBT serialization and compression to `ChunkFlow-SaveNBT` (`min(16, cores/2)` auto threads, bounded queue of 512 with `CallerRunsPolicy`) without touching main-thread `ChunkDataEvent.Save` listeners.
- **🔄 Pooled Zlib & Zero-Alloc Scratch Buffers:** Reuses thread-local `Inflater` and `Deflater` instances, `REUSABLE_BAOS` with exact-size copying, `SECTOR_WRITE_BUF` (trailing-only zero-pad), and fast-path `PAYLOAD_SCRATCH` (`compression == 2`). Default save compression is level `1` (`BEST_SPEED`).
- **🛡️ Atomic Reader Leases & Self-Healing Reads:** `RegionFileLease` CAS guards stop the cache trimmer from evicting a file mid-read. If an eviction race occurs, ChunkFlow transparently re-opens the live file to guarantee zero false nulls and zero lost chunks.
- **🧹 Intelligent Idle-Only LRU Cache:** Raises open region files from 256 to 512 (configurable 64 to 4,096) and evicts only idle regions instead of wiping the whole cache at once.
- **🎯 Velocity-Projected Directional Streaming:** Projects chunk send priority forward along player heading and server-side position deltas (walking, Elytra, mounts, modded flight) using TimSort-safe `DirectionalScore` math.
- **🧩 Cleanroom Lazy Field Initialization:** Initializes mixin-owned fields lazily on first access to prevent CleanMix constructor-merge NPEs in singleplayer and dedicated server runtimes.

---

## 📊 Performance & Benchmarks

Measured with the standalone `RegionTorture` stress harness (Linux x86_64, 8 concurrent worker threads, 32,000 randomized reads across real `.mca` files) and verified by the shared `model_check.py` suite (**79 / 79 pass**):

| Benchmark Metric | Vanilla / Standard Forge | ChunkFlow 1.0.1 | Improvement |
| :--- | :--- | :--- | :--- |
| **Region Read Throughput** | ~91,650 reads/sec | **~268,784 reads/sec** | **+193% (2.93x faster)** |
| **High-Concurrency Same-File Reads** | Serialized behind RAF lock | **Fully parallel (`pread64`)** | **Up to 5.9x faster** |
| **Batched Header Flushes (modeled)** | ~80 syscalls | **3 flushes** | **Read-after-write verified** |
| **Concurrent Writer Integrity** | Cursor contention risk | **`StampedLock`, 0 torn reads** | **100% Data Integrity** |
| **Zlib & BAOS Allocations** | Fresh objects per chunk | **Pooled `ThreadLocal` + exact copy** | **Near-zero churn (~1.3 GB saved)** |
| **Region Cache Eviction** | Destructive full purge (256) | **Idle-only LRU trim** | **Zero Cache Thrashing** |
| **Fast-Travel Chunk Streaming** | Radial Euclidean (stalls ahead) | **Velocity-projected cone** | **Eliminates Void Holes** |

---

## 📦 Requirements & Installation

### Requirements
- **Modpack:** `RLCraft Dregora v1.2.0-beta-3.1` (exclusive target)
- **Minecraft:** `1.12.2`
- **Mod Loader:** [Cleanroom](https://github.com/CleanroomMC/Cleanroom) `0.6.x+` (recommended) or [Minecraft Forge](https://files.minecraftforge.net/) `14.23.5.2864+`
- **Core Dependency:** [**MixinBooter**](https://www.curseforge.com/minecraft/mc-mods/mixinbooter) `10.2+` (`11.8+` recommended on plain Forge)
- **Required Companion Mods (all three required):**
  - `chunkflow-1.0.1.jar`
  - `worldflow-1.0.3.jar` ([WorldFlow](https://www.curseforge.com/minecraft/mc-mods/worldflow))
  - `OTG-Flow-1.12.2-v9.7.1V.jar` ([OTG-Flow](https://www.curseforge.com/minecraft/mc-mods/openterraingenerator-flow-edition))
- **Java:** Java 8 through Java 25 supported

### Installation
1. Back up your worlds first.
2. Make sure **MixinBooter** (`10.2+`) is installed in your `mods/` folder.
3. Remove any stock `OpenTerrainGenerator-*.jar` if present (incompatible with the Flow stack).
4. Place **all three JARs** (`chunkflow-1.0.1.jar`, `worldflow-1.0.3.jar`, and `OTG-Flow-1.12.2-v9.7.1V.jar`) into your `mods/` folder.
5. Launch the game!

---

## 🛠️ In-Game Commands

Requires OP / Permission Level 2 *(aliases: `/chunkpipe`, `/cpipeline`)*:

- `/chunkflow stats`: Live report of worker threads, pool capacity, off-thread chunks loaded, cached regions, and zlib reuse counters.
- `/chunkflow threads <0|n>`: Dynamically change the worker thread count at runtime (`0` = automatic `cores - 1`).
- `/chunkflow toggle`: Toggle async chunk I/O parallelism on or off without restarting.
- `/chunkflow region stats`: Display region read throughput, decompressed chunk counters, and zlib cache metrics.
- `/chunkflow region toggle`: Toggle the fast lock-free region I/O path.
- `/chunkflow region clear`: Reset cumulative region read statistics.
- `/chunkflow directional stats`: Show directional chunk sending metrics, biased calls, and boosted chunk counts.
- `/chunkflow directional toggle`: Toggle velocity-projected directional chunk ordering.
- `/chunkflow directional clear`: Reset directional metrics.
- `/chunkflow reload`: Hot-reload settings from `config/chunkflow.cfg`.

---

## ⚙️ Configuration (`config/chunkflow.cfg`)

| Section | Key | Default | Description |
| :--- | :--- | :---: | :--- |
| **Async Chunk I/O** | `Enable` | `true` | Master toggle for multi-core `ChunkIOExecutor`. |
| **Async Chunk I/O** | `I/O Threads` | `0` | Worker count (`0` = `cores - 1`, auto-capped at 4; max 64). |
| **Async Chunk I/O** | `Max Threads` / `Min Threads` | `8` / `2` | Bounds for automatic and player-scaled worker counts. |
| **Async Chunk I/O** | `Scale With Players` | `false` | Dynamically scale workers between `Min` and `Max`. |
| **Async Chunk I/O** | `Async Save NBT` | `true` | Offload detached chunk save NBT serialization/compression to `ChunkFlow-SaveNBT`. |
| **Async Chunk I/O** | `Save NBT Threads` | `0` | Save pool size (`0` = auto: `min(16, cores/2)`). |
| **Region File I/O** | `Enable` | `true` | Master toggle for lock-free positional region I/O. |
| **Region File I/O** | `Enable Zlib Pooling` | `true` | Reuse pooled `Inflater` / `Deflater` instances. |
| **Region File I/O** | `Enable Fast Decompression` | `true` | Fast custom decompression path in `RegionFile#getChunkDataInputStream`. |
| **Region File I/O** | `Max Cache Size` | `512` | Open region file cap before idle LRU trim (`64` to `4096`; vanilla is `256`). |
| **Region File I/O** | `Compression Level` | `1` | Zlib save level (`0`=none, `1`=`BEST_SPEED`, `6`=default, `9`=`BEST_COMPRESSION`). |
| **Directional Chunks** | `Enable Mod` | `true` | Enable velocity-projected chunk send ordering. |
| **Directional Chunks** | `Velocity Bias Weight` | `0.6` | Forward cone bias factor (`0.1` to `0.9`). |
| **Directional Chunks** | `Min Velocity Threshold Sq` | `0.04` | Minimum speed squared `(blocks/tick)^2` to activate directional bias. |
| **Directional Chunks** | `Debug Logging` | `false` | Console logging for directional and pool resizing diagnostics. |

---

## ❓ Frequently Asked Questions (FAQ)

**Q: Can ChunkFlow corrupt my world saves?**
**A:** No corruption issues remain in testing across Overworld, Nether, The End, Lost Cities, The Aether, and The Underneath. Reads and writes are guarded by `StampedLock` stamps and atomic `RegionFileLease` CAS checks, and every build is verified with `RegionTorture` (0 torn reads) and `model_check.py` (79 / 79 pass). Still, always treat the Flow stack as experimental and back up your worlds.

**Q: Does ChunkFlow generate new chunks?**
**A:** No. ChunkFlow optimizes reading, saving, compressing, and streaming chunks. Parallel multi-core terrain generation is handled by its required companions **WorldFlow** and **OTG-Flow**.

**Q: Can I run ChunkFlow without WorldFlow or OTG-Flow?**
**A:** No. All three mods enforce mutual hard dependencies at startup because they are engineered and tested together specifically for `RLCraft Dregora v1.2.0-beta-3.1`.

**Q: Is ChunkFlow compatible with Chunk-Pregenerator?**
**A:** Yes. ChunkFlow includes built-in Chunk-Pregenerator detection and enables safe concurrent region file interop automatically.

**Q: Can I use ChunkFlow in a modpack or fork it?**
**A:** Yes. ChunkFlow is licensed under the open-source **GPL-3.0** license. Note that it is made exclusively for `RLCraft Dregora v1.2.0-beta-3.1` and is on indefinite hiatus, so anyone is welcome to fork and maintain it.

---

## 🔗 Links & Community

- **Source Code & Archive:** [GitHub](https://github.com/Brilliafy/ChunkFlow)
- **Required Companion Mods:** [WorldFlow](https://www.curseforge.com/minecraft/mc-mods/worldflow) (Multi-Core Worldgen) | [OTG-Flow](https://www.curseforge.com/minecraft/mc-mods/openterraingenerator-flow-edition) (Concurrent OTG World Engine)
