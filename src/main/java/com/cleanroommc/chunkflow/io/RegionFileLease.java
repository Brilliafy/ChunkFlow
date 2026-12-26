package com.cleanroommc.chunkflow.io;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lock-free active-operation lease for a region file.
 *
 * <p>The low bits count active readers and writers. The high bit is a sticky
 * "closed for new operations" flag. Closing is split in two lock-free steps:
 * mark closed, then physically close only when the last active operation
 * releases. That lets eviction/shutdown return immediately without ever closing
 * the file under an in-flight positional read or write.</p>
 */
public final class RegionFileLease {

    private static final int CLOSED_BIT = 1 << 30;
    private static final int COUNT_MASK = CLOSED_BIT - 1;

    private final AtomicInteger state = new AtomicInteger(0);

    public boolean tryAcquire() {
        while (true) {
            int current = this.state.get();
            if ((current & CLOSED_BIT) != 0) {
                return false;
            }
            if (this.state.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    /**
     * Releases one active operation.
     *
     * @return true only when this release took the lease from "closed with this
     *         last active op" to "closed and idle"; the caller must physically
     *         close the file exactly once.
     */
    public boolean release() {
        while (true) {
            int current = this.state.get();
            int active = current & COUNT_MASK;
            if (active == 0) {
                return false;
            }
            int next = current - 1;
            if (this.state.compareAndSet(current, next)) {
                return (next & CLOSED_BIT) != 0 && (next & COUNT_MASK) == 0;
            }
        }
    }

    /** @return true only if this call moved the lease from idle to closed. */
    public boolean tryClose() {
        return this.state.compareAndSet(0, CLOSED_BIT);
    }

    /**
     * Marks the lease closed without mutating the active count.
     *
     * @return true if there are no active operations, so the caller must close
     *         the file now; false means the last active operation's release()
     *         is responsible for the physical close.
     */
    public boolean forceClose() {
        while (true) {
            int current = this.state.get();
            if ((current & CLOSED_BIT) != 0) {
                return (current & COUNT_MASK) == 0;
            }
            int next = current | CLOSED_BIT;
            if (this.state.compareAndSet(current, next)) {
                return (next & COUNT_MASK) == 0;
            }
        }
    }

    public boolean isClosed() {
        return (this.state.get() & CLOSED_BIT) != 0;
    }

    public int readers() {
        return this.state.get() & COUNT_MASK;
    }
}
