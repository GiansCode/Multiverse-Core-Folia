package org.mvplugins.multiverse.core.utils.scheduler;

import java.util.concurrent.atomic.AtomicBoolean;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Scheduling for Folia and its forks, where there is no main thread. World wide state belongs to the global region,
 * blocks belong to the region that ticks their chunk and entities belong to whichever region they are currently in.
 * <br/>
 * This is the only class that may reference the region scheduler API, so that it never gets loaded on servers
 * that do not have it.
 */
final class RegionSchedulerAdapter implements SchedulerAdapter {

    private final Plugin plugin;

    RegionSchedulerAdapter(@NotNull Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean isRegionized() {
        return true;
    }

    @Override
    public boolean isGlobalThread() {
        return Bukkit.isGlobalTickThread();
    }

    @Override
    public boolean isOwnedByCurrentThread(@NotNull Entity entity) {
        return Bukkit.isOwnedByCurrentRegion(entity);
    }

    @Override
    public boolean isOwnedByCurrentThread(@NotNull Location location) {
        return Bukkit.isOwnedByCurrentRegion(location);
    }

    @Override
    public @NotNull TaskHandle runGlobal(@NotNull Runnable task, long delayTicks) {
        return handle(delayTicks <= 0
                ? Bukkit.getGlobalRegionScheduler().run(plugin, scheduledTask -> task.run())
                : Bukkit.getGlobalRegionScheduler().runDelayed(plugin, scheduledTask -> task.run(), delayTicks));
    }

    @Override
    public @NotNull TaskHandle runForEntity(
            @NotNull Entity entity, @NotNull Runnable task, @Nullable Runnable retired, long delayTicks) {
        // The retired callback is only guaranteed for tasks that were accepted, run it ourselves otherwise.
        AtomicBoolean retiredCalled = new AtomicBoolean();
        Runnable retireOnce = () -> {
            if (retired != null && retiredCalled.compareAndSet(false, true)) {
                retired.run();
            }
        };
        ScheduledTask scheduled = delayTicks <= 0
                ? entity.getScheduler().run(plugin, scheduledTask -> task.run(), retireOnce)
                : entity.getScheduler().runDelayed(plugin, scheduledTask -> task.run(), retireOnce, delayTicks);
        if (scheduled == null) {
            retireOnce.run();
            return TaskHandle.NONE;
        }
        return handle(scheduled);
    }

    @Override
    public @NotNull TaskHandle runForEntityTimer(
            @NotNull Entity entity, @NotNull Runnable task, @Nullable Runnable retired, long delayTicks, long periodTicks) {
        ScheduledTask scheduled = entity.getScheduler().runAtFixedRate(
                plugin, scheduledTask -> task.run(), retired, Math.max(1, delayTicks), Math.max(1, periodTicks));
        if (scheduled == null) {
            if (retired != null) {
                retired.run();
            }
            return TaskHandle.NONE;
        }
        return handle(scheduled);
    }

    @Override
    public @NotNull TaskHandle runAtLocation(@NotNull Location location, @NotNull Runnable task) {
        return handle(Bukkit.getRegionScheduler().run(plugin, location, scheduledTask -> task.run()));
    }

    @Override
    public @NotNull TaskHandle runAsync(@NotNull Runnable task) {
        return handle(Bukkit.getAsyncScheduler().runNow(plugin, scheduledTask -> task.run()));
    }

    private TaskHandle handle(ScheduledTask task) {
        return task::cancel;
    }
}
