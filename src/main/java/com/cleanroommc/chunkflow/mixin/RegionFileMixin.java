package com.cleanroommc.chunkflow.mixin;

import com.cleanroommc.chunkflow.ChunkFlow;
import com.cleanroommc.chunkflow.config.ModConfig;
import com.cleanroommc.chunkflow.io.FastZlibPool;
import com.cleanroommc.chunkflow.io.IRegionFile;
import com.cleanroommc.chunkflow.io.RegionChunkReader;
import com.cleanroommc.chunkflow.io.RegionFileCacheHelper;
import com.cleanroommc.chunkflow.io.RegionFileLease;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.chunk.storage.RegionFile;
import net.minecraft.world.chunk.storage.RegionFileCache;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.annotation.Nullable;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.StampedLock;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Lock-free region reads for ChunkFlow.
 *
 * <p>Reads use positional {@link FileChannel#read(java.nio.ByteBuffer, long)}
 * and a {@link StampedLock} optimistic stamp over the offset table. Writers use
 * positional writes under the write stamp; the shared RandomAccessFile cursor is
 * never touched by readers. Active reads and writes share a lock-free lease so
 * cache eviction/shutdown only marks closed and defers the physical close to the
 * last in-flight operation.</p>
 */
@Mixin(RegionFile.class)
public abstract class RegionFileMixin implements IRegionFile {

    @Unique
    private static ThreadLocal<Integer> SELF_HEAL_DEPTH;

    @Unique
    private static ThreadLocal<Integer> chunkflow$selfHealDepth() {
        ThreadLocal<Integer> depth = SELF_HEAL_DEPTH;
        if (depth == null) {
            depth = ThreadLocal.withInitial(() -> 0);
            SELF_HEAL_DEPTH = depth;
        }
        return depth;
    }

    @Shadow
    private RandomAccessFile dataFile;

    @Shadow
    @Final
    private File fileName;

    @Shadow
    private int[] offsets;

    @Shadow
    private int[] chunkTimestamps;

    @Shadow
    private List<Boolean> sectorFree;

    @Shadow
    protected abstract boolean outOfBounds(int x, int z);

    @Shadow
    private int getOffset(int x, int z) {
        throw new AssertionError();
    }

    @Shadow
    private void setOffset(int x, int z, int offset) throws IOException {
        throw new AssertionError();
    }

    @Shadow
    private void setChunkTimestamp(int x, int z, int timestamp) throws IOException {
        throw new AssertionError();
    }

    @Shadow
    private void write(int sectorNumber, byte[] data, int length) throws IOException {
        throw new AssertionError();
    }

    @Unique
    private volatile RegionFileLease chunkflow$lease;
    @Unique
    private volatile StampedLock chunkflow$lock;
    @Unique
    private volatile FileChannel chunkflow$channel;
    @Unique
    private volatile long chunkflow$lastAccess = System.currentTimeMillis();
    @Unique
    private volatile AtomicBoolean chunkflow$physicalClosed;
    /** Shadow of sectorFree where bit i == true means sector i is free (O(N/64) scans). */
    @Unique
    private volatile BitSet chunkflow$sectorFreeBits;
    /** In-flight async save payloads keyed by (localX | (localZ << 5)) for exact read-after-write consistency. */
    @Unique
    private volatile java.util.concurrent.ConcurrentHashMap<Integer, byte[]> chunkflow$pendingSaves;

    @Unique
    private java.util.concurrent.ConcurrentHashMap<Integer, byte[]> chunkflow$pendingSaves() {
        java.util.concurrent.ConcurrentHashMap<Integer, byte[]> map = this.chunkflow$pendingSaves;
        if (map == null) {
            synchronized (this) {
                map = this.chunkflow$pendingSaves;
                if (map == null) {
                    map = new java.util.concurrent.ConcurrentHashMap<>();
                    this.chunkflow$pendingSaves = map;
                }
            }
        }
        return map;
    }

    /**
     * @author ChunkFlow
     * @reason pooled zlib compression via FastZlibPool + async write on ChunkFlow-SaveNBT-*
     *         with exact read-after-write visibility through chunkflow$pendingSaves.
     */
    @Overwrite
    @Nullable
    public java.io.DataOutputStream getChunkDataOutputStream(final int x, final int z) {
        if (this.outOfBounds(x, z)) {
            return null;
        }
        if (!ModConfig.REGION.enabled || !ModConfig.REGION.enableZlibPooling) {
            return new java.io.DataOutputStream(new java.io.BufferedOutputStream(
                    new java.util.zip.DeflaterOutputStream(new java.io.ByteArrayOutputStream(8096) {
                        @Override
                        public void close() throws IOException {
                            chunkflow$writeInternal(x, z, this.buf, this.count);
                        }
                    })));
        }
        final int slot = (x & 31) | ((z & 31) << 5);
        final RegionFileMixin self = this;
        return new java.io.DataOutputStream(new java.io.ByteArrayOutputStream(8096) {
            @Override
            public void close() throws IOException {
                final byte[] raw = this.buf;
                final int rawLen = this.count;
                if (ModConfig.ASYNC.enabled && ModConfig.ASYNC.asyncSaveNbt) {
                    long tCopy = System.nanoTime();
                    final byte[] rawCopy = java.util.Arrays.copyOf(raw, rawLen);
                    com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_RAW_COPY_NANOS.addAndGet(System.nanoTime() - tCopy);
                    com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_RAW_BYTES.addAndGet(rawLen);
                    com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_SUBMITTED.incrementAndGet();
                    final java.util.concurrent.ConcurrentHashMap<Integer, byte[]> pending = self.chunkflow$pendingSaves();
                    pending.put(slot, rawCopy);
                    com.cleanroommc.chunkflow.io.ChunkIOExecutorHelper.submitSaveNbt(() -> {
                        long tStart = System.nanoTime();
                        try {
                            long tComp = System.nanoTime();
                            byte[] compressed = FastZlibPool.compressChunk(rawCopy, 0, rawCopy.length);
                            com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_COMPRESS_NANOS.addAndGet(System.nanoTime() - tComp);
                            com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_COMPRESSED_BYTES.addAndGet(compressed.length);
                            long tWrite = System.nanoTime();
                            self.chunkflow$writeInternal(x, z, compressed, compressed.length);
                            com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_WRITE_NANOS.addAndGet(System.nanoTime() - tWrite);
                        } finally {
                            pending.remove(slot, rawCopy);
                            com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_COMPLETED.incrementAndGet();
                            com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_MAX_NANOS.accumulateAndGet(
                                    System.nanoTime() - tStart, Math::max);
                        }
                    });
                } else {
                    com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_RAW_BYTES.addAndGet(rawLen);
                    com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_SUBMITTED.incrementAndGet();
                    long tComp = System.nanoTime();
                    byte[] compressed = FastZlibPool.compressChunk(raw, 0, rawLen);
                    com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_COMPRESS_NANOS.addAndGet(System.nanoTime() - tComp);
                    com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_COMPRESSED_BYTES.addAndGet(compressed.length);
                    long tWrite = System.nanoTime();
                    self.chunkflow$writeInternal(x, z, compressed, compressed.length);
                    com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_WRITE_NANOS.addAndGet(System.nanoTime() - tWrite);
                    com.cleanroommc.chunkflow.io.ChunkFlowMetrics.SAVE_COMPLETED.incrementAndGet();
                }
            }
        });
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunkflow$captureChannel(File file, CallbackInfo ci) {
        this.chunkflow$channel = this.dataFile != null ? this.dataFile.getChannel() : null;
        if (this.dataFile == null) {
            // Constructor swallowed an IOException; mark the lease closed so isClosed()
            // never depends on an unsynchronized read of dataFile.
            this.chunkflow$lease().forceClose();
        }
        if (this.chunkflow$physicalClosed == null) {
            this.chunkflow$physicalClosed = new AtomicBoolean(false);
        }
        BitSet bits = new BitSet(this.sectorFree != null ? this.sectorFree.size() : 0);
        if (this.sectorFree != null) {
            for (int i = 0; i < this.sectorFree.size(); i++) {
                if (Boolean.TRUE.equals(this.sectorFree.get(i))) {
                    bits.set(i);
                }
            }
        }
        this.chunkflow$sectorFreeBits = bits;
    }

    @Unique
    private BitSet chunkflow$sectorBits() {
        BitSet bits = this.chunkflow$sectorFreeBits;
        if (bits == null) {
            synchronized (this) {
                bits = this.chunkflow$sectorFreeBits;
                if (bits == null) {
                    bits = new BitSet(this.sectorFree != null ? this.sectorFree.size() : 0);
                    if (this.sectorFree != null) {
                        for (int i = 0; i < this.sectorFree.size(); i++) {
                            if (Boolean.TRUE.equals(this.sectorFree.get(i))) {
                                bits.set(i);
                            }
                        }
                    }
                    this.chunkflow$sectorFreeBits = bits;
                }
            }
        }
        return bits;
    }

    @Unique
    private RegionFileLease chunkflow$lease() {
        RegionFileLease lease = this.chunkflow$lease;
        if (lease == null) {
            synchronized (this) {
                lease = this.chunkflow$lease;
                if (lease == null) {
                    lease = new RegionFileLease();
                    this.chunkflow$lease = lease;
                }
            }
        }
        return lease;
    }

    @Unique
    private FileChannel chunkflow$channel() {
        FileChannel channel = this.chunkflow$channel;
        if (channel == null) {
            RandomAccessFile raf = this.dataFile;
            if (raf != null) {
                channel = raf.getChannel();
                this.chunkflow$channel = channel;
            }
        }
        return channel;
    }

    @Unique
    private StampedLock chunkflow$lock() {
        StampedLock lock = this.chunkflow$lock;
        if (lock == null) {
            synchronized (this) {
                lock = this.chunkflow$lock;
                if (lock == null) {
                    lock = new StampedLock();
                    this.chunkflow$lock = lock;
                }
            }
        }
        return lock;
    }

    @Unique
    private AtomicBoolean chunkflow$physicalClosed() {
        AtomicBoolean closed = this.chunkflow$physicalClosed;
        if (closed == null) {
            synchronized (this) {
                closed = this.chunkflow$physicalClosed;
                if (closed == null) {
                    closed = new AtomicBoolean(false);
                    this.chunkflow$physicalClosed = closed;
                }
            }
        }
        return closed;
    }

    /** Batched header dirty state: flush offsets[1024]+chunkTimestamps[1024] in one 8 KiB write. */
    @Unique
    private volatile boolean chunkflow$headerDirty;
    @Unique
    private int chunkflow$dirtyHeaderCount;
    @Unique
    private static final int HEADER_FLUSH_THRESHOLD = 16;
    @Unique
    private static final int MAX_POOLED_WRITE_BUF = 262144;
    @Unique
    private static final byte[] ZERO_PAD = new byte[4096];
    @Unique
    private static final ThreadLocal<java.nio.ByteBuffer> HEADER_BUF =
            ThreadLocal.withInitial(() -> java.nio.ByteBuffer.allocate(8192));
    @Unique
    private static final ThreadLocal<java.nio.ByteBuffer> SECTOR_WRITE_BUF =
            ThreadLocal.withInitial(() -> java.nio.ByteBuffer.allocate(32768));

    @Unique
    private void chunkflow$writeAllFully(FileChannel channel, java.nio.ByteBuffer buf, long pos) throws IOException {
        buf.flip();
        long off = pos;
        while (buf.hasRemaining()) {
            off += channel.write(buf, off);
        }
    }

    @Unique
    private void chunkflow$flushHeaderLocked() {
        if (!this.chunkflow$headerDirty) {
            return;
        }
        FileChannel channel = this.chunkflow$channel();
        if (channel == null || !channel.isOpen() || this.offsets == null || this.chunkTimestamps == null) {
            return;
        }
        try {
            java.nio.ByteBuffer hbuf = HEADER_BUF.get();
            hbuf.clear();
            for (int i = 0; i < 1024; i++) {
                hbuf.putInt(this.offsets[i]);
            }
            for (int i = 0; i < 1024; i++) {
                hbuf.putInt(this.chunkTimestamps[i]);
            }
            chunkflow$writeAllFully(channel, hbuf, 0L);
            this.chunkflow$headerDirty = false;
            this.chunkflow$dirtyHeaderCount = 0;
        } catch (IOException ioe) {
            ChunkFlow.LOGGER.warn("[ChunkFlow] Failed to flush batched region header for {}", this.fileName, ioe);
        }
    }

    @Override
    public void chunkflow$flushHeaderIfDirty() {
        if (!this.chunkflow$headerDirty) {
            return;
        }
        StampedLock lock = this.chunkflow$lock();
        if (lock == null) {
            return;
        }
        long stamp = lock.writeLock();
        try {
            chunkflow$flushHeaderLocked();
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    @Unique
    private void chunkflow$writeSectorsContiguous(int sectorNumber, byte[] data, int length, int sectorCount) throws IOException {
        FileChannel channel = this.chunkflow$channel();
        if (channel == null || !channel.isOpen()) {
            this.write(sectorNumber, data, length);
            return;
        }
        int totalBytes = sectorCount * 4096;
        java.nio.ByteBuffer buf;
        if (totalBytes <= MAX_POOLED_WRITE_BUF) {
            buf = SECTOR_WRITE_BUF.get();
            if (buf.capacity() < totalBytes) {
                int next = Math.min(MAX_POOLED_WRITE_BUF, Math.max(totalBytes, buf.capacity() << 1));
                buf = java.nio.ByteBuffer.allocate(next);
                SECTOR_WRITE_BUF.set(buf);
            }
            buf.clear();
            buf.putInt(length + 1);
            buf.put((byte) 2);
            buf.put(data, 0, length);
            int pad = totalBytes - (5 + length);
            while (pad > 0) {
                int chunk = Math.min(pad, ZERO_PAD.length);
                buf.put(ZERO_PAD, 0, chunk);
                pad -= chunk;
            }
        } else {
            buf = java.nio.ByteBuffer.allocate(totalBytes);
            buf.putInt(length + 1);
            buf.put((byte) 2);
            buf.put(data, 0, length);
            // Remaining bytes in freshly allocated heap ByteBuffer are guaranteed zero-padded.
            buf.position(totalBytes);
        }
        chunkflow$writeAllFully(channel, buf, (long) sectorNumber * 4096L);
    }

    @Unique
    private void chunkflow$markHeaderDirtyLocked(int x, int z, int newOffset, int timestamp) {
        int idx = x + z * 32;
        if (this.offsets != null) {
            this.offsets[idx] = newOffset;
        }
        if (this.chunkTimestamps != null) {
            this.chunkTimestamps[idx] = timestamp;
        }
        this.chunkflow$headerDirty = true;
        if (++this.chunkflow$dirtyHeaderCount >= HEADER_FLUSH_THRESHOLD) {
            chunkflow$flushHeaderLocked();
        }
    }

    /** Physical close runs exactly once, on the thread that releases the last lease. */
    @Unique
    private void chunkflow$maybeClosePhysical(boolean closeNow) {
        if (!closeNow || !this.chunkflow$physicalClosed().compareAndSet(false, true)) {
            return;
        }
        StampedLock lock = this.chunkflow$lock();
        if (lock == null) {
            this.chunkflow$channel = null;
            RandomAccessFile raf = this.dataFile;
            this.dataFile = null;
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {
                }
            }
            return;
        }
        long stamp = lock.writeLock();
        try {
            // Flush any buffered offsets/timestamps before closing the channel!
            chunkflow$flushHeaderLocked();
            this.chunkflow$channel = null;
            RandomAccessFile raf = this.dataFile;
            this.dataFile = null;
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {
                }
            }
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    @Override
    public boolean chunkflow$isClosed() {
        return this.chunkflow$lease().isClosed();
    }

    @Override
    public void chunkflow$setClosed(boolean closed) {
        if (closed) {
            this.chunkflow$lease().forceClose();
            this.chunkflow$maybeClosePhysical(this.chunkflow$lease().readers() == 0);
        }
    }

    @Override
    public long chunkflow$getLastAccess() {
        long access = this.chunkflow$lastAccess;
        return access == 0L ? System.currentTimeMillis() : access;
    }

    @Override
    public void chunkflow$touch() {
        this.chunkflow$lastAccess = System.currentTimeMillis();
    }

    @Override
    public boolean chunkflow$tryCloseLease() {
        return this.chunkflow$lease().tryClose();
    }

    @Override
    public boolean chunkflow$forceCloseLease() {
        return this.chunkflow$lease().forceClose();
    }

    @Override
    public int chunkflow$readers() {
        return this.chunkflow$lease().readers();
    }

    /**
     * @author ChunkFlow
     * @reason positional pread64 + StampedLock optimistic read path (no per-file monitor)
     */
    @Overwrite
    @Nullable
    public DataInputStream getChunkDataInputStream(int x, int z) {
        this.chunkflow$touch();
        if (this.outOfBounds(x, z)) {
            return null;
        }
        java.util.concurrent.ConcurrentHashMap<Integer, byte[]> pending = this.chunkflow$pendingSaves;
        if (pending != null) {
            byte[] inFlight = pending.get((x & 31) | ((z & 31) << 5));
            if (inFlight != null) {
                com.cleanroommc.chunkflow.io.ChunkFlowMetrics.PENDING_SAVE_HITS.incrementAndGet();
                return new DataInputStream(new ByteArrayInputStream(inFlight));
            }
        }
        if (!ModConfig.REGION.enabled) {
            return this.chunkflow$readVanilla(x, z);
        }
        RegionFileLease lease = this.chunkflow$lease();
        if (!lease.tryAcquire()) {
            return this.chunkflow$reopenAndRead(x, z);
        }
        DataInputStream result = null;
        boolean channelDead = false;
        try {
            FileChannel channel = this.chunkflow$channel();
            if (channel == null || !channel.isOpen()) {
                channelDead = true;
            } else {
                result = this.chunkflow$readOnce(x, z);
            }
        } finally {
            boolean closeNow = lease.release();
            this.chunkflow$maybeClosePhysical(closeNow);
        }
        if (channelDead) {
            return this.chunkflow$reopenAndRead(x, z);
        }
        if (result == null) {
            FileChannel channel = this.chunkflow$channel();
            if (channel == null || !channel.isOpen()) {
                return this.chunkflow$reopenAndRead(x, z);
            }
        }
        return result;
    }

    /** Config-disabled path: vanilla RandomAccessFile + InflaterInputStream semantics. */
    @Unique
    @Nullable
    private DataInputStream chunkflow$readVanilla(int x, int z) {
        RegionFileLease lease = this.chunkflow$lease();
        if (!lease.tryAcquire()) {
            return this.chunkflow$reopenAndRead(x, z);
        }
        DataInputStream result = null;
        boolean dead = false;
        try {
            synchronized (this) {
                long stamp = this.chunkflow$lock().readLock();
                try {
                    RandomAccessFile raf = this.dataFile;
                    if (raf == null || raf.getChannel() == null || !raf.getChannel().isOpen()) {
                        dead = true;
                    } else {
                        result = this.chunkflow$readVanillaLocked(raf, x, z);
                    }
                } finally {
                    this.chunkflow$lock().unlockRead(stamp);
                }
            }
        } finally {
            boolean closeNow = lease.release();
            this.chunkflow$maybeClosePhysical(closeNow);
        }
        if (dead) {
            return this.chunkflow$reopenAndRead(x, z);
        }
        return result;
    }

    @Unique
    @Nullable
    private DataInputStream chunkflow$readVanillaLocked(RandomAccessFile raf, int x, int z) {
        try {
            int i = this.getOffset(x, z);
            if (i == 0) {
                return null;
            }
            int j = i >> 8;
            int k = i & 255;
            if (k == 255) {
                raf.seek(j * 4096);
                k = (raf.readInt() + 4) / 4096 + 1;
            }
            if (j + k > this.sectorFree.size()) {
                return null;
            }
            raf.seek((long) j * 4096L);
            int length = raf.readInt();
            if (length > 4096 * k || length <= 0) {
                return null;
            }
            byte compression = raf.readByte();
            byte[] payload = new byte[length - 1];
            raf.readFully(payload);
            if (compression == 1) {
                return new DataInputStream(new BufferedInputStream(
                        new GZIPInputStream(new ByteArrayInputStream(payload))));
            } else if (compression == 2) {
                return new DataInputStream(new BufferedInputStream(
                        new InflaterInputStream(new ByteArrayInputStream(payload))));
            }
            return null;
        } catch (IOException e) {
            return null;
        }
    }

    @Unique
    private DataInputStream chunkflow$readOnce(int x, int z) {
        FileChannel channel = this.chunkflow$channel();
        if (channel == null || !channel.isOpen()) {
            return null;
        }

        long stamp = this.chunkflow$lock().tryOptimisticRead();
        int offset = this.getOffset(x, z);
        if (offset == 0) {
            if (!this.chunkflow$lock().validate(stamp)) {
                long readStamp = this.chunkflow$lock().readLock();
                try {
                    offset = this.getOffset(x, z);
                    if (offset == 0) {
                        return null;
                    }
                    return RegionChunkReader.read(channel, offset, this.sectorFree.size(), x, z, this.fileName.getName());
                } catch (IOException e) {
                    return null;
                } finally {
                    this.chunkflow$lock().unlockRead(readStamp);
                }
            }
            return null;
        }
        int sectors = this.sectorFree.size();

        DataInputStream result = null;
        Throwable failure = null;
        try {
            result = RegionChunkReader.read(channel, offset, sectors, x, z, this.fileName.getName());
        } catch (Throwable t) {
            failure = t;
        }

        if (!this.chunkflow$lock().validate(stamp)) {
            // A write landed while we were reading; redo under the shared stamp.
            long readStamp = this.chunkflow$lock().readLock();
            try {
                offset = this.getOffset(x, z);
                if (offset == 0) {
                    return null;
                }
                return RegionChunkReader.read(channel, offset, this.sectorFree.size(), x, z, this.fileName.getName());
            } catch (IOException e) {
                return null;
            } finally {
                this.chunkflow$lock().unlockRead(readStamp);
            }
        }

        if (failure != null) {
            if (failure instanceof IOException) {
                if (!channel.isOpen()) {
                    return null;
                }
                return null;
            }
            if (failure instanceof RuntimeException) {
                throw (RuntimeException) failure;
            }
            if (failure instanceof Error) {
                throw (Error) failure;
            }
            return null;
        }
        return result;
    }

    /**
     * The file was evicted between cache lookup and read, or its channel died.
     * Never return a false null and never open r.0.0 by accident: compute global
     * chunk coordinates from this file name, reopen the exact same region file
     * through the cache, then read local x,z.
     */
    @Unique
    @Nullable
    private DataInputStream chunkflow$reopenAndRead(int x, int z) {
        int depth = RegionFileMixin.chunkflow$selfHealDepth().get();
        if (depth >= 2 || this.fileName == null || this.fileName.getParentFile() == null) {
            return null;
        }
        int[] regionCoords = RegionFileCacheHelper.parseRegionCoords(this.fileName);
        if (regionCoords == null) {
            return null;
        }
        RegionFileMixin.chunkflow$selfHealDepth().set(depth + 1);
        try {
            File regionDir = this.fileName.getParentFile();
            File worldDir = regionDir != null ? regionDir.getParentFile() : null;
            if (worldDir == null) {
                return null;
            }
            int globalChunkX = (regionCoords[0] << 5) + x;
            int globalChunkZ = (regionCoords[1] << 5) + z;
            RegionFile live = RegionFileCache.createOrLoadRegionFile(worldDir, globalChunkX, globalChunkZ);
            if (live == null || live == (Object) this) {
                return null;
            }
            return live.getChunkDataInputStream(x, z);
        } catch (Throwable t) {
            return null;
        } finally {
            RegionFileMixin.chunkflow$selfHealDepth().set(depth);
        }
    }

    /**
     * @author ChunkFlow
     * @reason keep the vanilla RandomAccessFile write path under the write stamp,
     *         exclude positional readers, and defer physical close until all active
     *         reads/writes drain.
     */
    @Overwrite
    protected void write(int x, int z, byte[] data, int length) {
        this.chunkflow$writeInternal(x, z, data, length);
    }

    @Override
    public void chunkflow$writeRaw(int x, int z, byte[] data, int length) {
        this.chunkflow$writeInternal(x, z, data, length);
    }

    @Unique
    private void chunkflow$writeInternal(int x, int z, byte[] data, int length) {
        RegionFileLease lease = this.chunkflow$lease();
        if (!lease.tryAcquire()) {
            this.chunkflow$writeViaReopen(x, z, data, length);
            return;
        }
        boolean needReopen = false;
        try {
            long stamp = this.chunkflow$lock().writeLock();
            try {
                if (this.dataFile == null || this.dataFile.getChannel() == null || !this.dataFile.getChannel().isOpen()) {
                    needReopen = true;
                } else {
                    this.chunkflow$writeLocked(x, z, data, length);
                }
            } finally {
                this.chunkflow$lock().unlockWrite(stamp);
            }
        } finally {
            boolean closeNow = lease.release();
            this.chunkflow$maybeClosePhysical(closeNow);
        }
        if (needReopen) {
            this.chunkflow$writeViaReopen(x, z, data, length);
        }
    }

    @Unique
    private void chunkflow$writeViaReopen(int x, int z, byte[] data, int length) {
        int depth = RegionFileMixin.chunkflow$selfHealDepth().get();
        if (depth >= 2 || this.fileName == null || this.fileName.getParentFile() == null) {
            ChunkFlow.LOGGER.warn("[ChunkFlow] Dropped write to closed region handle {} at local ({},{})", this.fileName, x, z);
            return;
        }
        int[] regionCoords = RegionFileCacheHelper.parseRegionCoords(this.fileName);
        if (regionCoords == null) {
            return;
        }
        RegionFileMixin.chunkflow$selfHealDepth().set(depth + 1);
        try {
            File regionDir = this.fileName.getParentFile();
            File worldDir = regionDir != null ? regionDir.getParentFile() : null;
            if (worldDir == null) {
                return;
            }
            int globalChunkX = (regionCoords[0] << 5) + x;
            int globalChunkZ = (regionCoords[1] << 5) + z;
            RegionFile live = RegionFileCache.createOrLoadRegionFile(worldDir, globalChunkX, globalChunkZ);
            if (live != null && live != (Object) this) {
                if (live instanceof IRegionFile) {
                    ((IRegionFile) live).chunkflow$writeRaw(x, z, data, length);
                } else {
                    ChunkFlow.LOGGER.warn("[ChunkFlow] Live region handle {} is not an IRegionFile; dropped rerouted write", this.fileName);
                }
            }
        } catch (Throwable t) {
            ChunkFlow.LOGGER.warn("[ChunkFlow] Failed to reroute write to live region file {}", this.fileName, t);
        } finally {
            RegionFileMixin.chunkflow$selfHealDepth().set(depth);
        }
    }

    @Unique
    private void chunkflow$writeLocked(int x, int z, byte[] data, int length) {
        try {
            int i = this.getOffset(x, z);
            int j = i >> 8;
            int k = i & 255;
            if (k == 255) {
                this.dataFile.seek(j * 4096);
                k = (this.dataFile.readInt() + 4) / 4096 + 1;
            }
            int l = (length + 5) / 4096 + 1;

            if (l >= 256 && !Boolean.parseBoolean(System.getProperty("forge.enableExtendedSave", "true"))) {
                return;
            }

            int nowSec = (int) (MinecraftServer.getCurrentTimeMillis() / 1000L);
            if (j != 0 && k == l) {
                this.chunkflow$writeSectorsContiguous(j, data, length, l);
                this.chunkflow$markHeaderDirtyLocked(x, z, i, nowSec);
            } else {
                BitSet bits = this.chunkflow$sectorBits();
                int sectorCount = this.sectorFree.size();
                for (int i1 = 0; i1 < k; ++i1) {
                    int idx = j + i1;
                    if (idx >= 0 && idx < sectorCount) {
                        this.sectorFree.set(idx, Boolean.TRUE);
                        bits.set(idx);
                    }
                }

                // O(N/64) contiguous free-run search via BitSet word operations (no boxing).
                int l1 = -1;
                int j1 = 0;
                int runStart = bits.nextSetBit(0);
                while (runStart >= 0 && runStart < sectorCount) {
                    int runEnd = bits.nextClearBit(runStart);
                    if (runEnd > sectorCount) {
                        runEnd = sectorCount;
                    }
                    if (runEnd - runStart >= l) {
                        l1 = runStart;
                        j1 = runEnd - runStart;
                        break;
                    }
                    runStart = bits.nextSetBit(runEnd);
                }

                if (j1 >= l) {
                    j = l1;
                    for (int j2 = 0; j2 < l; ++j2) {
                        this.sectorFree.set(j + j2, Boolean.FALSE);
                        bits.clear(j + j2);
                    }

                    // Write payload before publishing the new header offset so a crash
                    // cannot leave the offset pointing at unwritten/garbage sectors.
                    this.chunkflow$writeSectorsContiguous(j, data, length, l);
                    this.chunkflow$markHeaderDirtyLocked(x, z, l1 << 8 | (l > 255 ? 255 : l), nowSec);
                } else {
                    j = this.sectorFree.size();
                    for (int i2 = 0; i2 < l; ++i2) {
                        this.sectorFree.add(Boolean.FALSE);
                    }
                    bits.clear(j, j + l);

                    // Single contiguous padded positional write replaces per-sector empty() loop + write().
                    this.chunkflow$writeSectorsContiguous(j, data, length, l);
                    this.chunkflow$markHeaderDirtyLocked(x, z, j << 8 | (l > 255 ? 255 : l), nowSec);
                }
            }

            this.chunkflow$touch();
        } catch (IOException ioexception) {
            ioexception.printStackTrace();
        }
    }

    /** 4 KB of zeroes; vanilla's EMPTY_SECTOR is private, so keep our own (lazy). */
    @Unique
    private static byte[] EMPTY;

    @Unique
    private static byte[] chunkflow$empty() {
        byte[] empty = EMPTY;
        if (empty == null) {
            empty = new byte[4096];
            EMPTY = empty;
        }
        return empty;
    }

    /**
     * @author ChunkFlow
     * @reason mark closed immediately, never spin/sleep or close under active I/O;
     *         the last active operation performs the physical close.
     */
    @Overwrite
    public void close() throws IOException {
        boolean closeNow = this.chunkflow$lease().forceClose();
        this.chunkflow$maybeClosePhysical(closeNow);
    }
}
