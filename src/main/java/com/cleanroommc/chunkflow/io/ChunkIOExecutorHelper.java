package com.cleanroommc.chunkflow.io;

import com.cleanroommc.chunkflow.ChunkFlow;
import net.minecraft.world.World;
import net.minecraftforge.common.chunkio.ChunkIOExecutor;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Helper to gracefully await and drain in-flight chunk I/O worker reads before dimension unloads
 * or server stopping.
 *
 * <p>Strictly respects Forge's ChunkIOProvider contract: does NOT remove queued tasks or manually
 * invoke callbacks from outside. The synchronized RegionFile.close() and ConcurrentHashMap in
 * RegionFileCache remain the authoritative safety net against races.</p>
 */
public final class ChunkIOExecutorHelper {

    private static Map<?, ?> tasksMap;
    private static Field worldField;
    private static Method runFinishedMethod;
    private static volatile boolean reflectionInitialized = false;

    private static final ConcurrentHashMap<Object, Object> ACTIVE_WORLDS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Object, CompletableFuture<Void>> ACTIVE_FUTURES = new ConcurrentHashMap<>();
    private static final Object NO_WORLD = new Object();
    private static Field providerChunkInfoField;

    /** Dedicated daemon executor for off-thread chunk save NBT serialization/compression. */
    private static volatile java.util.concurrent.ExecutorService saveNbtExecutor;
    private static final java.util.concurrent.atomic.AtomicInteger PENDING_SAVE_TASKS =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private static java.util.concurrent.ExecutorService getSaveNbtExecutor() {
        java.util.concurrent.ExecutorService exec = saveNbtExecutor;
        if (exec == null || exec.isShutdown()) {
            synchronized (ChunkIOExecutorHelper.class) {
                exec = saveNbtExecutor;
                if (exec == null || exec.isShutdown()) {
                    int configured = com.cleanroommc.chunkflow.config.ModConfig.ASYNC.saveNbtThreads;
                    int threads = configured > 0
                            ? Math.min(64, configured)
                            : Math.max(1, Math.min(16, Runtime.getRuntime().availableProcessors() / 2));
                    java.util.concurrent.atomic.AtomicInteger idx = new java.util.concurrent.atomic.AtomicInteger(1);
                    exec = new java.util.concurrent.ThreadPoolExecutor(
                            threads, threads, 60L, TimeUnit.SECONDS,
                            new java.util.concurrent.LinkedBlockingQueue<>(512),
                            r -> {
                                Thread t = new Thread(r, "ChunkFlow-SaveNBT-" + idx.getAndIncrement());
                                t.setDaemon(true);
                                t.setPriority(Thread.NORM_PRIORITY - 2);
                                return t;
                            },
                            new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
                    saveNbtExecutor = exec;
                }
            }
        }
        return exec;
    }

    /**
     * Submits a race-free detached chunk save NBT/compression task to ChunkFlow's I/O pool
     * when {@code ModConfig.ASYNC.asyncSaveNbt} is enabled; otherwise runs inline.
     */
    public static void submitSaveNbt(Runnable task) {
        if (task == null) {
            return;
        }
        if (!com.cleanroommc.chunkflow.config.ModConfig.ASYNC.enabled
                || !com.cleanroommc.chunkflow.config.ModConfig.ASYNC.asyncSaveNbt) {
            task.run();
            return;
        }
        PENDING_SAVE_TASKS.incrementAndGet();
        try {
            getSaveNbtExecutor().execute(() -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    ChunkFlow.LOGGER.warn("[ChunkFlow] Async save NBT task failed", t);
                } finally {
                    PENDING_SAVE_TASKS.decrementAndGet();
                }
            });
        } catch (Throwable rejected) {
            PENDING_SAVE_TASKS.decrementAndGet();
            task.run();
        }
    }

    public static void drainSaveTasks() {
        long deadline = System.currentTimeMillis() + 15_000L;
        while (PENDING_SAVE_TASKS.get() > 0 && System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(250_000L);
        }
    }

    public static void shutdownSaveExecutor() {
        drainSaveTasks();
        java.util.concurrent.ExecutorService exec;
        synchronized (ChunkIOExecutorHelper.class) {
            exec = saveNbtExecutor;
            saveNbtExecutor = null;
        }
        if (exec != null) {
            exec.shutdown();
            try {
                if (!exec.awaitTermination(5L, TimeUnit.SECONDS)) {
                    exec.shutdownNow();
                }
            } catch (InterruptedException e) {
                exec.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    public static int getPendingSaveTaskCount() {
        return PENDING_SAVE_TASKS.get();
    }

    private ChunkIOExecutorHelper() {
    }

    public static void trackStart(Object provider) {
        if (provider == null) {
            return;
        }
        initReflection();
        World world = null;
        try {
            if (providerChunkInfoField != null) {
                Object key = providerChunkInfoField.get(provider);
                if (key != null && worldField != null) {
                    world = (World) worldField.get(key);
                }
            }
        } catch (Throwable ignored) {
        }
        if (provider instanceof IChunkIOProvider) {
            ACTIVE_FUTURES.put(provider, ((IChunkIOProvider) provider).chunkflow$completion());
        }
        ACTIVE_WORLDS.put(provider, world != null ? world : NO_WORLD);
    }

    public static void trackFinish(Object provider) {
        if (provider != null) {
            ACTIVE_WORLDS.remove(provider);
            CompletableFuture<Void> future = ACTIVE_FUTURES.remove(provider);
            if (future == null && provider instanceof IChunkIOProvider) {
                future = ((IChunkIOProvider) provider).chunkflow$completion();
            }
            if (future != null) {
                future.complete(null);
            }
        }
    }

    /**
     * Forge 1.12.2 already backs ChunkIOExecutor.tasks with a concurrent map. No reflective
     * replacement is needed; this helper only observes the map to drain reads on shutdown.
     */
    private static void initReflection() {
        if (reflectionInitialized) {
            return;
        }
        initReflectionLocked();
    }

    private static synchronized void initReflectionLocked() {
        if (reflectionInitialized) {
            return;
        }
        try {
            Field tasksField = ChunkIOExecutor.class.getDeclaredField("tasks");
            tasksField.setAccessible(true);
            tasksMap = (Map<?, ?>) tasksField.get(null);

            Class<?> queuedChunkClass = Class.forName("net.minecraftforge.common.chunkio.QueuedChunk");
            worldField = queuedChunkClass.getDeclaredField("world");
            worldField.setAccessible(true);

            Class<?> providerClass = Class.forName("net.minecraftforge.common.chunkio.ChunkIOProvider");
            runFinishedMethod = providerClass.getDeclaredMethod("runFinished");
            runFinishedMethod.setAccessible(true);
            providerChunkInfoField = providerClass.getDeclaredField("chunkInfo");
            providerChunkInfoField.setAccessible(true);

            reflectionInitialized = true;
        } catch (Throwable t) {
            ChunkFlow.LOGGER.error("[ChunkFlow] Failed to reflect ChunkIOExecutor fields", t);
            reflectionInitialized = true;
        }
    }

    private static boolean isRunFinished(Object provider) {
        if (runFinishedMethod != null && provider != null) {
            try {
                Boolean res = (Boolean) runFinishedMethod.invoke(provider);
                return res != null && res;
            } catch (Throwable ignored) {
            }
        }
        return true;
    }

    /**
     * Awaits in-flight chunk I/O worker reads for a specific world before it is unloaded or flushed.
     * Does NOT alter task state or dequeue tasks, preserving Forge's callback lifecycle.
     */
    private static CompletableFuture<Void> futureOf(Object provider) {
        if (provider instanceof IChunkIOProvider) {
            return ((IChunkIOProvider) provider).chunkflow$completion();
        }
        return null;
    }

    private static void awaitFuture(CompletableFuture<Void> future, long deadline) {
        if (future == null) return;
        long remaining = deadline - System.currentTimeMillis();
        if (remaining <= 0L) return;
        try {
            future.get(remaining, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
        }
    }

    private static boolean hasActiveFor(World world, String targetPath) {
        if (world == null && targetPath == null && !ACTIVE_WORLDS.isEmpty()) {
            return true;
        }
        for (Map.Entry<Object, Object> e : ACTIVE_WORLDS.entrySet()) {
            Object w = e.getValue();
            if (w == NO_WORLD && world == null && targetPath == null) {
                return true;
            }
            if (!(w instanceof World)) {
                continue;
            }
            World tw = (World) w;
            if (world != null && tw == world) {
                return true;
            }
            if (targetPath != null && tw.getSaveHandler() != null) {
                File saveDir = tw.getSaveHandler().getWorldDirectory();
                if (saveDir != null) {
                    String dirPath = saveDir.getAbsolutePath();
                    if (dirPath.equals(targetPath) || dirPath.startsWith(targetPath + File.separator)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static void waitFuturesForWorld(World world, String targetPath, long deadline) {
        for (Map.Entry<Object, CompletableFuture<Void>> e : ACTIVE_FUTURES.entrySet()) {
            Object w = ACTIVE_WORLDS.get(e.getKey());
            if (w == null) {
                continue;
            }
            if (world != null && w != world) {
                continue;
            }
            if (targetPath != null) {
                if (!(w instanceof World)) continue;
                World tw = (World) w;
                if (tw.getSaveHandler() == null) continue;
                File saveDir = tw.getSaveHandler().getWorldDirectory();
                if (saveDir == null) continue;
                String dirPath = saveDir.getAbsolutePath();
                if (!dirPath.equals(targetPath) && !dirPath.startsWith(targetPath + File.separator)) continue;
            }
            awaitFuture(e.getValue(), deadline);
        }
    }

    public static void drainWorldTasks(World world) {
        initReflection();
        long deadline = System.currentTimeMillis() + 30_000L;
        if (tasksMap != null) {
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (Map.Entry<?, ?> entry : tasksMap.entrySet()) {
                Object key = entry.getKey();
                Object provider = entry.getValue();
                if (key == null || provider == null) continue;
                try {
                    World taskWorld = (World) worldField.get(key);
                    if (world == null || taskWorld == world) {
                        if (!isRunFinished(provider)) {
                            CompletableFuture<Void> f = futureOf(provider);
                            if (f != null) futures.add(f);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            for (CompletableFuture<Void> f : futures) awaitFuture(f, deadline);
        }
        // Providers removed from tasksMap by syncChunkLoad may still be running.
        while (System.currentTimeMillis() < deadline && hasActiveFor(world, null)) {
            waitFuturesForWorld(world, null, deadline);
            if (System.currentTimeMillis() < deadline && hasActiveFor(world, null)) {
                LockSupport.parkNanos(200_000L);
            }
        }
        if (hasActiveFor(world, null)) {
            ChunkFlow.LOGGER.warn("[ChunkFlow] drainWorldTasks timed out with active chunk I/O tasks for world {}", world);
        }
    }

    public static void drainWorldTasks(File worldDir) {
        initReflection();
        if (worldDir == null) {
            drainWorldTasks((World) null);
            return;
        }
        String targetPath = worldDir.getAbsolutePath();
        long deadline = System.currentTimeMillis() + 30_000L;
        if (tasksMap != null) {
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (Map.Entry<?, ?> entry : tasksMap.entrySet()) {
                Object key = entry.getKey();
                Object provider = entry.getValue();
                if (key == null || provider == null) continue;
                try {
                    World taskWorld = (World) worldField.get(key);
                    if (taskWorld != null && taskWorld.getSaveHandler() != null) {
                        File saveDir = taskWorld.getSaveHandler().getWorldDirectory();
                        if (saveDir != null) {
                            String dirPath = saveDir.getAbsolutePath();
                            if ((dirPath.equals(targetPath) || dirPath.startsWith(targetPath + File.separator))
                                    && !isRunFinished(provider)) {
                                CompletableFuture<Void> f = futureOf(provider);
                                if (f != null) futures.add(f);
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            for (CompletableFuture<Void> f : futures) awaitFuture(f, deadline);
        }
        while (System.currentTimeMillis() < deadline && hasActiveFor(null, targetPath)) {
            waitFuturesForWorld(null, targetPath, deadline);
            if (System.currentTimeMillis() < deadline && hasActiveFor(null, targetPath)) {
                LockSupport.parkNanos(200_000L);
            }
        }
        if (hasActiveFor(null, targetPath)) {
            ChunkFlow.LOGGER.warn("[ChunkFlow] drainWorldTasks timed out with active chunk I/O tasks for {}", targetPath);
        }
    }

    public static void drainAll() {
        drainWorldTasks((World) null);
        drainSaveTasks();
    }
}
