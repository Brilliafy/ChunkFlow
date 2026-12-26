package com.cleanroommc.chunkflow.io;

import java.util.concurrent.CompletableFuture;

/** Direct accessor contract implemented by the ChunkIOProvider mixin (no reflection in map bins). */
public interface IChunkIOProvider {
    void chunkflow$addCallback(Runnable callback);

    void chunkflow$removeCallback(Runnable callback);

    boolean chunkflow$hasCallback();

    void chunkflow$syncCallback();

    boolean chunkflow$runFinished();

    CompletableFuture<Void> chunkflow$completion();
}
