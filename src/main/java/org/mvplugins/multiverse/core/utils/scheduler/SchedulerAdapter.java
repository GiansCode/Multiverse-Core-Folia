package org.mvplugins.multiverse.core.utils.scheduler;

import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * The server specific part of {@link CoreScheduler}.
 */
interface SchedulerAdapter {

    boolean isRegionized();

    boolean isGlobalThread();

    boolean isOwnedByCurrentThread(@NotNull Entity entity);

    boolean isOwnedByCurrentThread(@NotNull Location location);

    @NotNull TaskHandle runGlobal(@NotNull Runnable task, long delayTicks);

    @NotNull TaskHandle runForEntity(@NotNull Entity entity, @NotNull Runnable task, @Nullable Runnable retired, long delayTicks);

    @NotNull TaskHandle runForEntityTimer(
            @NotNull Entity entity, @NotNull Runnable task, @Nullable Runnable retired, long delayTicks, long periodTicks);

    @NotNull TaskHandle runAtLocation(@NotNull Location location, @NotNull Runnable task);

    @NotNull TaskHandle runAsync(@NotNull Runnable task);
}
