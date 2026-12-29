package org.mvplugins.multiverse.core.utils.scheduler;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Scheduling for servers with a single main thread. Everything ends up on the {@link org.bukkit.scheduler.BukkitScheduler}.
 */
final class BukkitSchedulerAdapter implements SchedulerAdapter {

    private final Plugin plugin;

    BukkitSchedulerAdapter(@NotNull Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean isRegionized() {
        return false;
    }

    @Override
    public boolean isGlobalThread() {
        return Bukkit.isPrimaryThread();
    }

    @Override
    public boolean isOwnedByCurrentThread(@NotNull Entity entity) {
        return Bukkit.isPrimaryThread();
    }

    @Override
    public boolean isOwnedByCurrentThread(@NotNull Location location) {
        return Bukkit.isPrimaryThread();
    }

    @Override
    public @NotNull TaskHandle runGlobal(@NotNull Runnable task, long delayTicks) {
        return handle(delayTicks <= 0
                ? Bukkit.getScheduler().runTask(plugin, task)
                : Bukkit.getScheduler().runTaskLater(plugin, task, delayTicks));
    }

    @Override
    public @NotNull TaskHandle runForEntity(
            @NotNull Entity entity, @NotNull Runnable task, @Nullable Runnable retired, long delayTicks) {
        return runGlobal(task, delayTicks);
    }

    @Override
    public @NotNull TaskHandle runForEntityTimer(
            @NotNull Entity entity, @NotNull Runnable task, @Nullable Runnable retired, long delayTicks, long periodTicks) {
        return handle(Bukkit.getScheduler().runTaskTimer(plugin, task, delayTicks, periodTicks));
    }

    @Override
    public @NotNull TaskHandle runAtLocation(@NotNull Location location, @NotNull Runnable task) {
        return runGlobal(task, 0);
    }

    @Override
    public @NotNull TaskHandle runAsync(@NotNull Runnable task) {
        return handle(Bukkit.getScheduler().runTaskAsynchronously(plugin, task));
    }

    private TaskHandle handle(BukkitTask task) {
        return task::cancel;
    }
}
