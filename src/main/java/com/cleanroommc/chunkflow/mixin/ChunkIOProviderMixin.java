package com.cleanroommc.chunkflow.mixin;

import com.cleanroommc.chunkflow.io.ChunkIOExecutorHelper;
import com.cleanroommc.chunkflow.io.IChunkIOProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.CompletableFuture;

/** Makes Forge's chunk I/O completion flag volatile and exposes direct accessors. */
@Mixin(targets = "net.minecraftforge.common.chunkio.ChunkIOProvider", remap = false)
public abstract class ChunkIOProviderMixin implements IChunkIOProvider {

    @Unique
    private volatile boolean chunkflow$ran;
    @Unique
    private final CompletableFuture<Void> chunkflow$done = new CompletableFuture<>();

    @Shadow(remap = false)
    public abstract void addCallback(Runnable callback);

    @Shadow(remap = false)
    public abstract void removeCallback(Runnable callback);

    @Shadow(remap = false)
    public abstract boolean hasCallback();

    @Shadow(remap = false)
    public abstract void syncCallback();

    @Override
    public void chunkflow$addCallback(Runnable callback) {
        this.addCallback(callback);
    }

    @Override
    public void chunkflow$removeCallback(Runnable callback) {
        this.removeCallback(callback);
    }

    @Override
    public boolean chunkflow$hasCallback() {
        return this.hasCallback();
    }

    @Override
    public void chunkflow$syncCallback() {
        this.syncCallback();
    }

    @Override
    public boolean chunkflow$runFinished() {
        return this.chunkflow$ran;
    }

    @Override
    public CompletableFuture<Void> chunkflow$completion() {
        return this.chunkflow$done;
    }

    @Inject(method = "run", at = @At("HEAD"), remap = false)
    private void chunkflow$trackStart(CallbackInfo ci) {
        ChunkIOExecutorHelper.trackStart(this);
    }

    @Inject(method = "run",
            at = @At(value = "FIELD",
                    target = "Lnet/minecraftforge/common/chunkio/ChunkIOProvider;ran:Z",
                    opcode = org.objectweb.asm.Opcodes.PUTFIELD,
                    shift = At.Shift.AFTER),
            remap = false)
    private void chunkflow$publishFinished(CallbackInfo ci) {
        this.chunkflow$ran = true;
        ChunkIOExecutorHelper.trackFinish(this);
    }

    /**
     * @author ChunkFlow
     * @reason volatile completion visibility for ChunkIOExecutor.tick/drain
     */
    @Overwrite(remap = false)
    public boolean runFinished() {
        return this.chunkflow$ran;
    }
}
