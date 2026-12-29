package org.mvplugins.multiverse.core.utils.scheduler;

import org.jetbrains.annotations.ApiStatus;

/**
 * A task that has been handed to the {@link CoreScheduler}.
 *
 * @since 5.10
 */
@ApiStatus.AvailableSince("5.10")
public interface TaskHandle {

    /**
     * A handle for a task that was never scheduled or has nothing left to cancel.
     */
    TaskHandle NONE = () -> { };

    /**
     * Cancels the task if it has not run yet. Repeating tasks stop repeating.
     */
    void cancel();
}
