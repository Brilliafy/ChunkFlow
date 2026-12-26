package com.cleanroommc.chunkflow.mixin;

import com.cleanroommc.chunkflow.ChunkFlow;
import com.cleanroommc.chunkflow.io.IChunkIOProvider;
import net.minecraftforge.common.chunkio.ChunkIOExecutor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Hooks into ChunkIOExecutor to:
 * 1. Ensure `tasks` is backed by a thread-safe ConcurrentHashMap.
 * 2. Guard `pool.remove(task)` in both `syncChunkLoad` and `dropQueuedChunkLoad` against concurrency races.
 * 3. Size the chunk I/O worker pool dynamically.
 *
 * Only hooks methods or bytecode sites whose descriptors contain no Minecraft types to remain compatible
 * with obfuscated runtimes when remap = false.
 */
@Mixin(value = ChunkIOExecutor.class, remap = false)
public abstract class ChunkIOExecutorMixin {

    /** Forge's chunk I/O executor: private static final ThreadPoolExecutor pool. */
    @Shadow(remap = false)
    private static ThreadPoolExecutor pool;

    @Shadow(remap = false)
    private static Map tasks;

    @Unique
    private static volatile Constructor<?> chunkflow$queuedCtor;
    @Unique
    private static volatile Constructor<?> chunkflow$providerCtor;

    @Unique
    private static void chunkflow$initIoReflection() {
        if (chunkflow$queuedCtor != null) {
            return;
        }
        chunkflow$initIoReflectionLocked();
    }

    @Unique
    private static synchronized void chunkflow$initIoReflectionLocked() {
        if (chunkflow$queuedCtor != null) {
            return;
        }
        try {
            Class<?> queued = Class.forName("net.minecraftforge.common.chunkio.QueuedChunk");
            Class<?> providerClass = Class.forName("net.minecraftforge.common.chunkio.ChunkIOProvider");
            chunkflow$queuedCtor = queued.getDeclaredConstructor(int.class, int.class,
                    net.minecraft.world.World.class);
            chunkflow$queuedCtor.setAccessible(true);
            chunkflow$providerCtor = providerClass.getDeclaredConstructor(
                    queued,
                    net.minecraft.world.chunk.storage.AnvilChunkLoader.class,
                    net.minecraft.world.gen.ChunkProviderServer.class);
            chunkflow$providerCtor.setAccessible(true);
        } catch (Throwable t) {
            ChunkFlow.LOGGER.error("[ChunkFlow] Failed to initialise ChunkIOExecutor reflection", t);
        }
    }

    @Unique
    private static Object chunkflow$newQueued(int x, int z, net.minecraft.world.World world) throws Exception {
        chunkflow$initIoReflection();
        return chunkflow$queuedCtor.newInstance(x, z, world);
    }

    /**
     * @author ChunkFlow
     * @reason create provider outside map bin lock; attach callback inside Map.compute atomically with tick/drop.
     */
    @Overwrite(remap = false)
    public static void queueChunkLoad(net.minecraft.world.World world,
                                      net.minecraft.world.chunk.storage.AnvilChunkLoader loader,
                                      net.minecraft.world.gen.ChunkProviderServer provider,
                                      int x, int z, Runnable runnable) {
        chunkflow$initIoReflection();
        if (chunkflow$providerCtor == null) {
            return;
        }
        final Object key;
        try {
            key = chunkflow$newQueued(x, z, world);
        } catch (Throwable t) {
            ChunkFlow.LOGGER.error("[ChunkFlow] Failed to create QueuedChunk", t);
            return;
        }
        final IChunkIOProvider fresh;
        try {
            fresh = (IChunkIOProvider) chunkflow$providerCtor.newInstance(key, loader, provider);
        } catch (Throwable t) {
            ChunkFlow.LOGGER.error("[ChunkFlow] Failed to create ChunkIOProvider", t);
            return;
        }
        final Object[] createdTask = new Object[1];
        final Object task;
        try {
            task = tasks.compute(key, (k, existing) -> {
                IChunkIOProvider target;
                if (existing != null) {
                    target = (IChunkIOProvider) existing;
                } else {
                    target = fresh;
                    createdTask[0] = fresh;
                }
                target.chunkflow$addCallback(runnable);
                return target;
            });
        } catch (Throwable t) {
            ChunkFlow.LOGGER.error("[ChunkFlow] Failed to queue chunk load", t);
            return;
        }
        if (createdTask[0] != null) {
            pool.execute((Runnable) task);
        }
    }

    /**
     * @author ChunkFlow
     * @reason callback removal and map removal happen atomically per queue key.
     */
    @Overwrite(remap = false)
    public static void dropQueuedChunkLoad(net.minecraft.world.World world, int x, int z, Runnable runnable) {
        chunkflow$initIoReflection();
        if (tasks == null) {
            return;
        }
        final Object key;
        try {
            key = chunkflow$newQueued(x, z, world);
        } catch (Throwable t) {
            return;
        }
        final Object[] dropped = new Object[1];
        tasks.compute(key, (k, existing) -> {
            if (existing == null) {
                return null;
            }
            IChunkIOProvider task = (IChunkIOProvider) existing;
            task.chunkflow$removeCallback(runnable);
            if (!task.chunkflow$hasCallback()) {
                dropped[0] = existing;
                return null;
            }
            return existing;
        });
        if (dropped[0] != null) {
            pool.remove((Runnable) dropped[0]);
        }
    }

    /**
     * @author ChunkFlow
     * @reason make finished-task removal atomic with callback attachment so callbacks
     *         added at the tick boundary are not lost.
     */
    @Overwrite(remap = false)
    public static void tick() {
        if (tasks == null || tasks.isEmpty()) {
            return;
        }
        for (Object entryObj : tasks.entrySet()) {
            Map.Entry entry = (Map.Entry) entryObj;
            final Object key = entry.getKey();
            final Object task = entry.getValue();
            if (key == null || task == null) continue;
            IChunkIOProvider provider = (IChunkIOProvider) task;
            if (!provider.chunkflow$runFinished()) continue;
            final boolean[] removed = new boolean[1];
            tasks.compute(key, (k, existing) -> {
                if (existing != task) return existing;
                IChunkIOProvider p = (IChunkIOProvider) existing;
                if (!p.chunkflow$runFinished()) return existing;
                removed[0] = true;
                return null;
            });
            if (removed[0]) {
                try {
                    if (provider.chunkflow$hasCallback()) {
                        provider.chunkflow$syncCallback();
                    }
                } catch (Throwable t) {
                    ChunkFlow.LOGGER.error("[ChunkFlow] Failed to sync finished ChunkIO task", t);
                }
            }
        }
    }

    /**
     * Forge derives the core pool size from player count ({@code max(1, players/50)}). We manage the
     * size through ChunkFlow's configurator.
     */
    @Inject(method = "adjustPoolSize", at = @At("HEAD"), cancellable = true, remap = false)
    private static void chunkPipeline$adjustPoolSize(int players, CallbackInfo ci) {
        ChunkFlow.adjustPoolSize(pool, players);
        ci.cancel();
    }

    /** Called once per server tick, before chunk work for the tick. Keeps the pool sized. */
    @Inject(method = "tick", at = @At("HEAD"), remap = false)
    private static void chunkPipeline$tick(CallbackInfo ci) {
        ChunkFlow.ensurePoolSize(pool);
    }

    /**
     * Guards pool.remove(task) in syncChunkLoad so concurrent removals/executions don't race.
     */
    @Redirect(
            method = "syncChunkLoad",
            at = @At(value = "INVOKE", target = "Ljava/util/concurrent/ThreadPoolExecutor;remove(Ljava/lang/Runnable;)Z"),
            remap = false
    )
    private static boolean chunkPipeline$guardSyncPoolRemove(ThreadPoolExecutor executor, Runnable task) {
        if (task == null) {
            return false;
        }
        try {
            // ThreadPoolExecutor.remove is already internally synchronized; never take
            // the provider monitor here, ChunkIOProvider.run() holds it during all I/O.
            return executor.remove(task);
        } catch (Throwable t) {
            return false;
        }
    }

}
