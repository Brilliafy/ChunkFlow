package com.cleanroommc.chunkflow.io;

import com.cleanroommc.chunkflow.config.ModConfig;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Lock-free positional region-chunk reader.
 *
 * <p>Reads are positional {@code FileChannel.read} calls ({@code pread64}) and never touch
 * the shared {@code RandomAccessFile} cursor. The 5-byte header is read first, then the exact
 * payload length is read, so Forge extended-save chunks larger than 2 MiB are handled without
 * a fixed sector cap.</p>
 */
public final class RegionChunkReader {

    private static final ThreadLocal<ByteBuffer> HEADER =
            ThreadLocal.withInitial(() -> ByteBuffer.allocateDirect(5));
    private static final int MAX_POOLED_PAYLOAD = 262144;
    private static final ThreadLocal<byte[]> PAYLOAD_SCRATCH =
            ThreadLocal.withInitial(() -> new byte[65536]);
    private static final int MAX_CHUNK_BYTES = 256 * 1024 * 1024;

    private RegionChunkReader() {
    }

    public static DataInputStream read(FileChannel channel, int offsetEntry, int sectorsInFile,
                                       int x, int z, String fileName) throws IOException {
        int sector = offsetEntry >>> 8;
        int sectors = offsetEntry & 255;
        if (sector <= 0 || sectors <= 0) {
            return null;
        }
        long fileSize = channel.size();
        long sectorPos = (long) sector * 4096L;
        if (sectors != 255 && sector + sectors > sectorsInFile) {
            throw new IOException("Invalid chunk (" + x + "," + z + ") offset " + sector
                    + " sectors " + sectors + " runs off end of " + fileName);
        }
        if (sectorPos + 5L > fileSize) {
            throw new IOException("Invalid chunk (" + x + "," + z + ") header past EOF in " + fileName);
        }

        ByteBuffer header = HEADER.get();
        header.clear();
        readFully(channel, header, sectorPos);
        header.flip();
        int length = header.getInt(0);
        byte compression = header.get(4);

        if (length <= 0 || length - 1 > MAX_CHUNK_BYTES) {
            throw new IOException("Invalid chunk (" + x + "," + z + ") size " + length + " in " + fileName);
        }
        if (sectors != 255 && length > sectors * 4096) {
            throw new IOException("Invalid chunk (" + x + "," + z + ") size " + length + " > "
                    + (sectors * 4096) + " in " + fileName);
        }
        if (sectors == 255) {
            int realSectors = (length + 4) / 4096 + 1;
            if (sectorPos + (long) realSectors * 4096L > fileSize && sectorPos + 5L + (length - 1L) > fileSize) {
                throw new IOException("Truncated extended chunk (" + x + "," + z + ") in " + fileName);
            }
        }
        if (sectorPos + 5L + (length - 1L) > fileSize) {
            throw new IOException("Truncated chunk (" + x + "," + z + ") payload in " + fileName);
        }

        int payloadLen = length - 1;
        boolean fastZlib = compression == 2 && ModConfig.REGION.enabled && ModConfig.REGION.enableFastDecompression;
        if (fastZlib) {
            byte[] payload;
            if (payloadLen <= MAX_POOLED_PAYLOAD) {
                payload = PAYLOAD_SCRATCH.get();
                if (payload.length < payloadLen) {
                    int next = Math.min(MAX_POOLED_PAYLOAD, Math.max(payloadLen, payload.length << 1));
                    payload = new byte[next];
                    PAYLOAD_SCRATCH.set(payload);
                }
            } else {
                payload = new byte[payloadLen];
            }
            readFully(channel, ByteBuffer.wrap(payload, 0, payloadLen), sectorPos + 5L);
            // FastZlibPool.decompressChunk copies out exact decompressed bytes immediately
            // and never retains a reference to payload.
            return FastZlibPool.decompressChunk(payload, 0, payloadLen);
        }

        byte[] payload = new byte[payloadLen];
        readFully(channel, ByteBuffer.wrap(payload), sectorPos + 5L);

        if (compression == 2) {
            return new DataInputStream(new BufferedInputStream(
                    new InflaterInputStream(new ByteArrayInputStream(payload))));
        }
        if (compression == 1) {
            return new DataInputStream(new BufferedInputStream(
                    new GZIPInputStream(new ByteArrayInputStream(payload))));
        }
        return null;
    }

    private static void readFully(FileChannel channel, ByteBuffer buffer, long position) throws IOException {
        long pos = position;
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, pos);
            if (read < 0) {
                throw new EOFException("Unexpected end of region file at " + pos);
            }
            pos += read;
        }
    }
}
