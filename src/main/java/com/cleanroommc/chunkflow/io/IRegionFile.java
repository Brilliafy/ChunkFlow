package com.cleanroommc.chunkflow.io;

public interface IRegionFile {

    boolean chunkflow$isClosed();

    void chunkflow$setClosed(boolean closed);

    long chunkflow$getLastAccess();

    void chunkflow$touch();

    /** @return true only if the file was idle (0 active ops) and is now permanently closed. */
    boolean chunkflow$tryCloseLease();

    /** @return true if there are no active operations and the file must be closed now. */
    boolean chunkflow$forceCloseLease();

    int chunkflow$readers();

    /** Raw compressed chunk write on this exact handle (used for rerouting after eviction). */
    void chunkflow$writeRaw(int x, int z, byte[] data, int length);

    /** Flushes any buffered offsets/timestamps header updates in a single 8 KiB positional write. */
    void chunkflow$flushHeaderIfDirty();
}
