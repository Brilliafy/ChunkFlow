package com.cleanroommc.chunkflow.io;

import com.cleanroommc.chunkflow.ChunkFlow;
import com.cleanroommc.chunkflow.config.ModConfig;
import net.minecraft.world.chunk.storage.RegionFile;
import net.minecraft.world.chunk.storage.RegionFileCache;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

public final class RegionFileCacheHelper {

    private static final ThreadLocal<File> FLUSHING_WORLD_DIR = new ThreadLocal<>();
    private static final ConcurrentHashMap<File, CompletableFuture<RegionFile>> OPENING = new ConcurrentHashMap<>();
    /** Approximate FIFO order for O(1) amortized cache trimming (no full map scan). */
    private static final java.util.concurrent.ConcurrentLinkedQueue<File> CACHE_ORDER =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.Set<File> CACHE_ORDER_SET = ConcurrentHashMap.newKeySet();

    private static void enqueueCacheOrder(File file) {
        if (file != null && CACHE_ORDER_SET.add(file)) {
            CACHE_ORDER.add(file);
        }
    }

    private RegionFileCacheHelper() {
    }

    /**
     * Lock-free single-flight open. Multiple workers may ask for the same not-yet-cached
     * region file concurrently; only the winner runs {@code new RegionFile(file)} (which
     * may create/initialize the 8 KiB header), everybody else waits on that exact result.
     * No duplicate handles, no header zeroing race.
     */
    public static RegionFile openOrGet(Map<File, RegionFile> map, File file, boolean mustExist) {
        while (true) {
            RegionFile current = map.get(file);
            if (current != null && !isClosed(current)) {
                touch(current);
                return current;
            }

            CompletableFuture<RegionFile> mine = new CompletableFuture<>();
            CompletableFuture<RegionFile> previous = OPENING.putIfAbsent(file, mine);
            if (previous != null) {
                RegionFile opened = null;
                try {
                    opened = previous.get(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (java.util.concurrent.TimeoutException te) {
                    ChunkFlow.LOGGER.warn("[ChunkFlow] Timed out waiting for region open of {}; failing this request without spinning", file);
                    return null;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                } catch (Throwable t) {
                    ChunkFlow.LOGGER.warn("[ChunkFlow] Waiting opener for {} failed: {}", file, t.toString());
                }
                if (opened != null && !isClosed(opened)) {
                    touch(opened);
                    return opened;
                }
                // The single opener already failed or produced an unusable handle;
                // retrying the constructor here could spin forever on persistent I/O error.
                return null;
            }

            try {
                // Re-check after becoming the single opener.
                current = map.get(file);
                if (current != null && !isClosed(current)) {
                    touch(current);
                    mine.complete(current);
                    return current;
                }
                if (mustExist && !file.exists()) {
                    mine.complete(null);
                    return null;
                }

                trimCacheIfNeeded(map);

                RegionFile created = new RegionFile(file);
                if (isClosed(created)) {
                    // RegionFile constructor swallows IOException and leaves dataFile null.
                    closeQuietly(created);
                    mine.complete(null);
                    return null;
                }
                touch(created);

                int replaceAttempts = 0;
                while (replaceAttempts++ < 8) {
                    current = map.get(file);
                    if (current != null && !isClosed(current)) {
                        closeQuietly(created);
                        touch(current);
                        mine.complete(current);
                        return current;
                    }
                    boolean replaced;
                    if (current == null) {
                        replaced = map.putIfAbsent(file, created) == null;
                    } else {
                        replaced = map.replace(file, current, created);
                        if (replaced) {
                            closeQuietly(current);
                        }
                    }
                    if (replaced) {
                        enqueueCacheOrder(file);
                        mine.complete(created);
                        return created;
                    }
                }
                closeQuietly(created);
                mine.complete(null);
                return null;
            } catch (Throwable t) {
                mine.completeExceptionally(t);
                ChunkFlow.LOGGER.error("[ChunkFlow] Failed to open region file {}", file, t);
                return null;
            } finally {
                OPENING.remove(file, mine);
            }
        }
    }

    public static void touch(RegionFile file) {
        if (file instanceof IRegionFile) {
            ((IRegionFile) file).chunkflow$touch();
        }
    }

    public static boolean isClosed(RegionFile file) {
        return file instanceof IRegionFile && ((IRegionFile) file).chunkflow$isClosed();
    }

    private static void closeQuietly(RegionFile file) {
        if (file != null) {
            try {
                file.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Parse {@code r.<regionX>.<regionZ>.mca}. Needed because RegionFile methods only
     * receive local 0..31 coordinates; self-heal must reopen the exact original file.
     */
    public static int[] parseRegionCoords(File fileName) {
        if (fileName == null) {
            return null;
        }
        String name = fileName.getName();
        if (!name.startsWith("r.") || !name.endsWith(".mca")) {
            return null;
        }
        String body = name.substring(2, name.length() - 4);
        int dot = body.indexOf('.');
        if (dot <= 0 || dot >= body.length() - 1) {
            return null;
        }
        try {
            int rx = Integer.parseInt(body.substring(0, dot));
            int rz = Integer.parseInt(body.substring(dot + 1));
            return new int[]{rx, rz};
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static void beforeFlush(File worldDir) {
        FLUSHING_WORLD_DIR.set(worldDir);
        ChunkIOExecutorHelper.drainWorldTasks(worldDir);
        ChunkIOExecutorHelper.drainSaveTasks();
        flushDirtyHeaders(worldDir);
    }

    /** Persists all buffered 8 KiB region headers belonging to {@code worldDir} (or all worlds if null). */
    public static void flushDirtyHeaders(File worldDir) {
        Map<File, RegionFile> map = getRegionsMap();
        if (map == null || map.isEmpty()) {
            return;
        }
        for (Map.Entry<File, RegionFile> entry : map.entrySet()) {
            File file = entry.getKey();
            RegionFile rf = entry.getValue();
            if (rf instanceof IRegionFile && (worldDir == null || (file != null && isUnderWorld(file, worldDir)))) {
                ((IRegionFile) rf).chunkflow$flushHeaderIfDirty();
            }
        }
    }

    public static void afterFlush() {
        FLUSHING_WORLD_DIR.remove();
    }

    public static File getFlushingWorldDir() {
        return FLUSHING_WORLD_DIR.get();
    }

    private static volatile Field cachedRegionsField;
    private static volatile boolean regionsFieldResolved;

    private static Field getRegionsByFileField() {
        if (regionsFieldResolved) {
            return cachedRegionsField;
        }
        synchronized (RegionFileCacheHelper.class) {
            if (regionsFieldResolved) {
                return cachedRegionsField;
            }
            Field resolved = null;
            try {
                resolved = RegionFileCache.class.getDeclaredField("REGIONS_BY_FILE");
            } catch (NoSuchFieldException e) {
                try {
                    resolved = RegionFileCache.class.getDeclaredField("field_76553_a");
                } catch (NoSuchFieldException e2) {
                    for (Field f : RegionFileCache.class.getDeclaredFields()) {
                        if (Map.class.isAssignableFrom(f.getType())) {
                            resolved = f;
                            break;
                        }
                    }
                }
            }
            if (resolved != null) {
                resolved.setAccessible(true);
            }
            cachedRegionsField = resolved;
            regionsFieldResolved = true;
            return resolved;
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<File, RegionFile> getRegionsMap() {
        Field field = getRegionsByFileField();
        if (field != null) {
            try {
                return (Map<File, RegionFile>) field.get(null);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static String normalizePath(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException ignored) {
            return file.getAbsolutePath();
        }
    }

    private static boolean isUnderWorld(File file, File worldDir) {
        try {
            String world = worldDir.getCanonicalPath();
            String path = file.getCanonicalPath();
            return path.startsWith(world + File.separator);
        } catch (Throwable ignored) {
            String world = worldDir.getAbsolutePath();
            String path = file.getAbsolutePath();
            return path.startsWith(world + File.separator);
        }
    }

    /**
     * Safely clears region file references without throwing ConcurrentModificationException.
     * Evicted handles are only marked closed here; in-flight I/O physically closes the
     * file on its last release, so shutdown/world-unload never pauses.
     */
    public static void clearRegionFileReferencesSafely(Map<File, RegionFile> map) {
        File flushingDir = FLUSHING_WORLD_DIR.get();
        if (flushingDir != null) {
            Iterator<Map.Entry<File, RegionFile>> iterator = map.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<File, RegionFile> entry = iterator.next();
                File file = entry.getKey();
                if (file != null && isUnderWorld(file, flushingDir)) {
                    iterator.remove();
                    RegionFile rf = entry.getValue();
                    if (rf != null) {
                        try {
                            rf.close();
                        } catch (IOException e) {
                            ChunkFlow.LOGGER.warn("[ChunkFlow] Error closing region file: {}", file, e);
                        }
                    }
                }
            }
        } else {
            Iterator<Map.Entry<File, RegionFile>> iterator = map.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<File, RegionFile> entry = iterator.next();
                iterator.remove();
                RegionFile rf = entry.getValue();
                if (rf != null) {
                    try {
                        rf.close();
                    } catch (IOException e) {
                        ChunkFlow.LOGGER.warn("[ChunkFlow] Error closing region file: {}", entry.getKey(), e);
                    }
                }
            }
        }
    }

    /**
     * Trims idle region files if the cache exceeds maxCacheSize. A file is only
     * closed after winning the active-lease CAS 0 -> closed.
     */
    public static void trimCacheIfNeeded(Map<File, RegionFile> map) {
        ChunkFlowMetrics.LAST_REGION_CACHE_SIZE.set(map.size());
        int max = ModConfig.REGION.maxCacheSize;
        if (map.size() < max) {
            return;
        }
        ChunkFlowMetrics.REGION_TRIM_COUNT.incrementAndGet();

        long now = System.currentTimeMillis();
        long idleThreshold = 30000L;
        int targetRemove = map.size() - (max * 3 / 4);
        int attempts = 0;
        int maxAttempts = Math.max(64, targetRemove * 8);
        boolean seeded = false;

        while (targetRemove > 0 && attempts++ < maxAttempts) {
            File file = CACHE_ORDER.poll();
            if (file == null) {
                if (seeded || map.isEmpty()) {
                    break;
                }
                seeded = true;
                for (File k : map.keySet()) {
                    enqueueCacheOrder(k);
                }
                continue;
            }
            CACHE_ORDER_SET.remove(file);
            RegionFile rf = map.get(file);
            if (rf == null) {
                continue;
            }
            if (isClosed(rf)) {
                if (map.remove(file, rf)) {
                    targetRemove--;
                }
                continue;
            }
            if (rf instanceof IRegionFile
                    && (now - ((IRegionFile) rf).chunkflow$getLastAccess()) > idleThreshold
                    && ((IRegionFile) rf).chunkflow$tryCloseLease()) {
                if (!map.remove(file, rf)) {
                    closeQuietly(rf);
                    continue;
                }
                closeQuietly(rf);
                targetRemove--;
            } else {
                // Preserve FIFO/CLOCK-like second chance for busy files without duplicating entries.
                enqueueCacheOrder(file);
            }
        }
    }

}
