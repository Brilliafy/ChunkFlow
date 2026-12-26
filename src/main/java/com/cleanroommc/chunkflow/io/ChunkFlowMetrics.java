package com.cleanroommc.chunkflow.io;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free diagnostics for ChunkFlow's region I/O, zlib pool, and async save pipeline.
 * Exposed via {@link #snapshot()} so WorldFlowTrace can include all ChunkFlow counters
 * in one unified TSV file without creating a hard compile-time dependency.
 */
public final class ChunkFlowMetrics {

    public static final AtomicLong SAVE_SUBMITTED = new AtomicLong();
    public static final AtomicLong SAVE_COMPLETED = new AtomicLong();
    public static final AtomicLong SAVE_RAW_BYTES = new AtomicLong();
    public static final AtomicLong SAVE_COMPRESSED_BYTES = new AtomicLong();
    public static final AtomicLong SAVE_RAW_COPY_NANOS = new AtomicLong();
    public static final AtomicLong SAVE_COMPRESS_NANOS = new AtomicLong();
    public static final AtomicLong SAVE_WRITE_NANOS = new AtomicLong();
    public static final AtomicLong SAVE_MAX_NANOS = new AtomicLong();
    public static final AtomicLong PENDING_SAVE_HITS = new AtomicLong();
    public static final AtomicLong REGION_TRIM_COUNT = new AtomicLong();
    public static final AtomicInteger LAST_REGION_CACHE_SIZE = new AtomicInteger();

    private ChunkFlowMetrics() {
    }

    /**
     * Returns a compact key=value snapshot for WorldFlowTrace / logs:
     * [0]=zlibDecomp [1]=zlibComp [2]=zlibReuses [3]=saveSub [4]=saveDone [5]=savePending
     * [6]=saveRawBytes [7]=saveCompBytes [8]=saveCopyNs [9]=saveCompNs [10]=saveWriteNs
     * [11]=saveMaxNs [12]=pendingSaveHits [13]=regionTrims [14]=regionCacheSize
     */
    public static long[] snapshot() {
        return new long[] {
                FastZlibPool.TOTAL_DECOMPRESSED_CHUNKS.get(),
                FastZlibPool.TOTAL_COMPRESSED_CHUNKS.get(),
                FastZlibPool.ZLIB_REUSES.get(),
                SAVE_SUBMITTED.get(),
                SAVE_COMPLETED.get(),
                ChunkIOExecutorHelper.getPendingSaveTaskCount(),
                SAVE_RAW_BYTES.get(),
                SAVE_COMPRESSED_BYTES.get(),
                SAVE_RAW_COPY_NANOS.get(),
                SAVE_COMPRESS_NANOS.get(),
                SAVE_WRITE_NANOS.get(),
                SAVE_MAX_NANOS.get(),
                PENDING_SAVE_HITS.get(),
                REGION_TRIM_COUNT.get(),
                LAST_REGION_CACHE_SIZE.get()
        };
    }
}
