package ch.fmartin.symphony.trello.testsupport;

import java.util.concurrent.Executor;

public final class OwnPlatformThread {
    /// Starts each task on a new platform thread, for operations that block or that a contention wait
    /// must see. ThreadMXBean lists only platform threads, and on a two-CPU machine the common pool has
    /// one worker, so a task queued there behind a blocked one never starts.
    public static final Executor OWN_PLATFORM_THREAD =
            task -> Thread.ofPlatform().daemon().start(task);

    private OwnPlatformThread() {}
}
