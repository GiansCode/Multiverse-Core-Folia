package org.mvplugins.multiverse.core.utils.scheduler;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import com.dumptruckman.minecraft.util.Logging;
import jakarta.inject.Inject;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jvnet.hk2.annotations.Service;

import org.mvplugins.multiverse.core.MultiverseCore;
import org.mvplugins.multiverse.core.utils.ReflectHelper;

/**
 * Runs tasks on the thread that is allowed to touch what the task works with.
 * <br/>
 * On Spigot and Paper that is always the main thread. On Folia and its forks (e.g. Canvas) there is no main thread:
 * world wide state such as game rules, time and loading or unloading worlds belongs to the global region, blocks
 * belong to the region ticking their chunk, and an entity belongs to the region it is currently in.
 * <br/>
 * The {@code run} methods always schedule. The {@code execute} methods run the task right away when the current
 * thread already owns the target and only schedule otherwise, which keeps behaviour on non-regionized servers
 * identical to calling the code directly.
 *
 * @since 5.10
 */
@ApiStatus.AvailableSince("5.10")
@Service
public final class CoreScheduler {

    private static final boolean REGIONIZED =
            ReflectHelper.hasClass("io.papermc.paper.threadedregions.RegionizedServer");

    /**
     * Whether the server splits the world into independently ticking regions, i.e. is Folia or a fork of it.
     *
     * @return True if this server has region threading.
     *
     * @since 5.10
     */
    @ApiStatus.AvailableSince("5.10")
    public static boolean isRegionizedServer() {
        return REGIONIZED;
    }

    private final SchedulerAdapter adapter;
    private volatile boolean ticking;

    @Inject
    CoreScheduler(@NotNull MultiverseCore plugin) {
        this.adapter = REGIONIZED ? new RegionSchedulerAdapter(plugin) : new BukkitSchedulerAdapter(plugin);
        if (REGIONIZED) {
            // Regions only start ticking after all plugins are enabled. Until then the startup thread is the only
            // one running and it is the one allowed to create worlds.
            adapter.runGlobal(() -> ticking = true, 0);
        } else {
            ticking = true;
        }
    }

    /**
     * Whether the server splits the world into independently ticking regions, i.e. is Folia or a fork of it.
     *
     * @return True if this server has region threading.
     */
    public boolean isRegionized() {
        return adapter.isRegionized();
    }

    /**
     * Whether the current thread may change world wide state. This is the main thread, or the global region
     * thread on regionized servers.
     *
     * @return True if the current thread owns world wide state.
     */
    public boolean isGlobalThread() {
        return adapter.isGlobalThread();
    }

    /**
     * Whether the current thread may load and unload worlds. Same as {@link #isGlobalThread()}, except that it also
     * allows the startup thread of a regionized server, as plugins get enabled before the regions start ticking.
     *
     * @return True if the current thread can manage worlds.
     */
    public boolean isGlobalOrStartupThread() {
        return adapter.isGlobalThread() || (!ticking && Bukkit.isPrimaryThread());
    }

    /**
     * Whether the current thread may read and change the given entity.
     *
     * @param entity The entity to check.
     * @return True if the current thread owns the entity.
     */
    public boolean isOwnedByCurrentThread(@NotNull Entity entity) {
        return adapter.isOwnedByCurrentThread(entity);
    }

    /**
     * Whether the current thread may read and change blocks around the given location.
     *
     * @param location The location to check.
     * @return True if the current thread owns the location.
     */
    public boolean isOwnedByCurrentThread(@NotNull Location location) {
        return location.getWorld() != null && adapter.isOwnedByCurrentThread(location);
    }

    /**
     * Runs a task on the global thread during the next tick.
     *
     * @param task The task to run.
     * @return The handle to cancel the task.
     */
    public @NotNull TaskHandle runGlobal(@NotNull Runnable task) {
        return adapter.runGlobal(guarded(task), 0);
    }

    /**
     * Runs a task on the global thread after a delay.
     *
     * @param task       The task to run.
     * @param delayTicks The number of ticks to wait.
     * @return The handle to cancel the task.
     */
    public @NotNull TaskHandle runGlobalLater(@NotNull Runnable task, long delayTicks) {
        return adapter.runGlobal(guarded(task), delayTicks);
    }

    /**
     * Runs a task on the global thread, right away if that is the current thread.
     *
     * @param task The task to run.
     */
    public void executeGlobal(@NotNull Runnable task) {
        if (isGlobalThread()) {
            task.run();
            return;
        }
        adapter.runGlobal(guarded(task), 0);
    }

    /**
     * Computes a value on the global thread, right away if that is the current thread.
     *
     * @param supplier The computation to run.
     * @param <T>      The type of the value.
     * @return A future holding the value, completed exceptionally if the computation throws.
     */
    public <T> @NotNull CompletableFuture<T> supplyGlobal(@NotNull Supplier<T> supplier) {
        CompletableFuture<T> future = new CompletableFuture<>();
        Runnable task = () -> complete(future, supplier);
        if (isGlobalOrStartupThread()) {
            task.run();
        } else {
            adapter.runGlobal(task, 0);
        }
        return future;
    }

    /**
     * Runs a task on the thread that owns the entity during its next tick.
     *
     * @param entity  The entity the task works with.
     * @param task    The task to run.
     * @param retired Run instead of the task if the entity got removed before the task could run.
     * @return The handle to cancel the task.
     */
    public @NotNull TaskHandle runForEntity(@NotNull Entity entity, @NotNull Runnable task, @Nullable Runnable retired) {
        return adapter.runForEntity(entity, guarded(task), retired, 0);
    }

    /**
     * Runs a task on the thread that owns the entity after a delay.
     *
     * @param entity     The entity the task works with.
     * @param task       The task to run.
     * @param retired    Run instead of the task if the entity got removed before the task could run.
     * @param delayTicks The number of ticks to wait.
     * @return The handle to cancel the task.
     */
    public @NotNull TaskHandle runForEntityLater(
            @NotNull Entity entity, @NotNull Runnable task, @Nullable Runnable retired, long delayTicks) {
        return adapter.runForEntity(entity, guarded(task), retired, delayTicks);
    }

    /**
     * Repeatedly runs a task on the thread that owns the entity, following it across regions and worlds, until the
     * entity is removed or the task is cancelled.
     *
     * @param entity      The entity the task works with.
     * @param task        The task to run.
     * @param retired     Run once the entity got removed.
     * @param delayTicks  The number of ticks to wait before the first run.
     * @param periodTicks The number of ticks between runs.
     * @return The handle to cancel the task.
     */
    public @NotNull TaskHandle runForEntityTimer(
            @NotNull Entity entity, @NotNull Runnable task, @Nullable Runnable retired, long delayTicks, long periodTicks) {
        return adapter.runForEntityTimer(entity, guarded(task), retired, delayTicks, periodTicks);
    }

    /**
     * Runs a task on the thread that owns the entity, right away if that is the current thread.
     *
     * @param entity  The entity the task works with.
     * @param task    The task to run.
     * @param retired Run instead of the task if the entity got removed before the task could run.
     */
    public void executeForEntity(@NotNull Entity entity, @NotNull Runnable task, @Nullable Runnable retired) {
        if (isOwnedByCurrentThread(entity)) {
            task.run();
            return;
        }
        adapter.runForEntity(entity, guarded(task), retired, 0);
    }

    /**
     * Runs a task on the thread that owns the blocks around a location, right away if that is the current thread.
     *
     * @param location The location the task works with.
     * @param task     The task to run.
     */
    public void executeAtLocation(@NotNull Location location, @NotNull Runnable task) {
        if (isOwnedByCurrentThread(location)) {
            task.run();
            return;
        }
        adapter.runAtLocation(location, guarded(task));
    }

    /**
     * Runs a task off any server thread. The task must not use the world, block or entity API.
     *
     * @param task The task to run.
     * @return The handle to cancel the task.
     */
    public @NotNull TaskHandle runAsync(@NotNull Runnable task) {
        return adapter.runAsync(guarded(task));
    }

    private static <T> void complete(CompletableFuture<T> future, Supplier<T> supplier) {
        try {
            future.complete(supplier.get());
        } catch (Throwable throwable) {
            future.completeExceptionally(throwable);
        }
    }

    private static Runnable guarded(Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (Throwable throwable) {
                Logging.severe("Scheduled task failed: %s", throwable);
                throwable.printStackTrace();
            }
        };
    }
}
