package org.mvplugins.multiverse.core.utils.compatibility;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import io.vavr.control.Try;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.event.Event;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import org.mvplugins.multiverse.core.utils.ReflectHelper;

/**
 * Access to the API that <a href="https://github.com/CraftCanvasMC/Canvas">Canvas</a> adds on top of Folia.
 * <br/>
 * Folia itself cannot unload worlds and fires no event when an entity teleports, uses a portal or respawns. Canvas
 * fills those gaps. Multiverse-Core is not compiled against the Canvas API, so everything here goes through
 * reflection and must only be used after checking that the feature is available.
 *
 * @since 5.10
 */
@ApiStatus.AvailableSince("5.10")
public final class CanvasCompatibility {

    /**
     * Fired before an entity is teleported. Cancellable.
     */
    public static final String TELEPORT_EVENT = "io.canvasmc.canvas.event.EntityTeleportAsyncEvent";

    /**
     * Fired before an entity goes through a portal. Cancellable.
     */
    public static final String PORTAL_EVENT = "io.canvasmc.canvas.event.EntityPortalAsyncEvent";

    /**
     * Fired when the respawn location of a player has been decided and may still be changed.
     */
    public static final String RESPAWN_EVENT = "io.canvasmc.canvas.event.PlayerRespawnAsyncEvent";

    /**
     * Fired before a world is unloaded. Cancellable.
     */
    public static final String WORLD_UNLOAD_EVENT = "io.canvasmc.canvas.event.world.WorldUnloadAsyncEvent";

    private static final Method UNLOAD_WORLD_ASYNC = ReflectHelper.tryGetClass("io.canvasmc.canvas.WorldUnloadResult")
            .flatMap(ignore -> ReflectHelper.tryGetMethod(
                    Server.class, "unloadWorldAsync", World.class, boolean.class, Consumer.class))
            .getOrNull();
    private static final boolean HAS_TELEPORT_EVENT = ReflectHelper.hasClass(TELEPORT_EVENT);
    private static final boolean HAS_PORTAL_EVENT = ReflectHelper.hasClass(PORTAL_EVENT);
    private static final boolean HAS_RESPAWN_EVENT = ReflectHelper.hasClass(RESPAWN_EVENT);
    private static final Map<String, Method> EVENT_METHODS = new ConcurrentHashMap<>();

    /**
     * Whether the server is Canvas.
     *
     * @return True if this is a Canvas server.
     */
    public static boolean isCanvas() {
        return HAS_TELEPORT_EVENT || HAS_RESPAWN_EVENT || UNLOAD_WORLD_ASYNC != null;
    }

    /**
     * Whether the server can unload worlds while it is running with region threading.
     *
     * @return True if {@link #unloadWorldAsync(World, boolean, Consumer)} can be used.
     */
    public static boolean canUnloadWorldAsync() {
        return UNLOAD_WORLD_ASYNC != null;
    }

    /**
     * Whether the server lets plugins veto teleports of entities.
     *
     * @return True if {@link #TELEPORT_EVENT} is fired.
     */
    public static boolean hasTeleportEvent() {
        return HAS_TELEPORT_EVENT;
    }

    /**
     * Whether the server lets plugins veto entities going through portals.
     *
     * @return True if {@link #PORTAL_EVENT} is fired.
     */
    public static boolean hasPortalEvent() {
        return HAS_PORTAL_EVENT;
    }

    /**
     * Whether the server lets plugins change where a player respawns.
     *
     * @return True if {@link #RESPAWN_EVENT} is fired.
     */
    public static boolean hasRespawnEvent() {
        return HAS_RESPAWN_EVENT;
    }

    /**
     * Unloads a world on a regionized server. Must be called from the global region thread.
     *
     * @param world    The world to unload.
     * @param save     Whether to save the world before it is unloaded.
     * @param callback Called with the name of the {@code WorldUnloadResult}, with {@code SUCCESS} meaning unloaded.
     * @return A failure if the server refused to start unloading the world, in which case the callback is not called.
     */
    public static @NotNull Try<Void> unloadWorldAsync(
            @NotNull World world, boolean save, @NotNull Consumer<String> callback) {
        if (UNLOAD_WORLD_ASYNC == null) {
            return Try.failure(new UnsupportedOperationException("This server cannot unload worlds."));
        }
        Consumer<Object> resultCallback = result -> callback.accept(String.valueOf(result));
        try {
            UNLOAD_WORLD_ASYNC.invoke(Bukkit.getServer(), world, save, resultCallback);
            return Try.success(null);
        } catch (InvocationTargetException e) {
            return Try.failure(e.getCause());
        } catch (ReflectiveOperationException e) {
            return Try.failure(e);
        }
    }

    /**
     * Gets where a {@link #TELEPORT_EVENT} teleports the entity from.
     *
     * @param event The teleport event.
     * @return The location the entity is leaving.
     */
    public static @NotNull Location getTeleportFrom(@NotNull Event event) {
        return (Location) invoke(event, "getFrom");
    }

    /**
     * Gets where a {@link #TELEPORT_EVENT} teleports the entity to.
     *
     * @param event The teleport event.
     * @return The location the entity is going to.
     */
    public static @NotNull Location getTeleportTo(@NotNull Event event) {
        return (Location) invoke(event, "getTo");
    }

    /**
     * Gets the world that the entity of a {@link #PORTAL_EVENT} is leaving.
     *
     * @param event The portal event.
     * @return The world the entity is leaving.
     */
    public static @NotNull World getPortalFrom(@NotNull Event event) {
        return (World) invoke(event, "getFrom");
    }

    /**
     * Gets the world that the entity of a {@link #PORTAL_EVENT} is going to.
     *
     * @param event The portal event.
     * @return The world the entity is going to.
     */
    public static @NotNull World getPortalTo(@NotNull Event event) {
        return (World) invoke(event, "getTo");
    }

    /**
     * Gets where the player of a {@link #RESPAWN_EVENT} is going to respawn.
     *
     * @param event The respawn event.
     * @return The location the player respawns at.
     */
    public static @NotNull Location getRespawnLocation(@NotNull Event event) {
        return (Location) invoke(event, "getRespawnLocation");
    }

    /**
     * Whether the player of a {@link #RESPAWN_EVENT} is respawning at their bed.
     *
     * @param event The respawn event.
     * @return True if the respawn location is the bed of the player.
     */
    public static boolean isBedSpawn(@NotNull Event event) {
        return (boolean) invoke(event, "isBedSpawn");
    }

    /**
     * Whether the player of a {@link #RESPAWN_EVENT} is respawning at their respawn anchor.
     *
     * @param event The respawn event.
     * @return True if the respawn location is the respawn anchor of the player.
     */
    public static boolean isAnchorSpawn(@NotNull Event event) {
        return (boolean) invoke(event, "isAnchorSpawn");
    }

    /**
     * Changes where the player of a {@link #RESPAWN_EVENT} respawns.
     *
     * @param event    The respawn event.
     * @param location The new respawn location.
     */
    public static void setRespawnLocation(@NotNull Event event, @NotNull Location location) {
        invoke(event, "setRespawnLocation", new Class<?>[] {Location.class}, location);
    }

    private static Object invoke(Event event, String methodName) {
        return invoke(event, methodName, new Class<?>[0]);
    }

    private static Object invoke(Event event, String methodName, Class<?>[] parameterTypes, Object... parameters) {
        try {
            Method method = EVENT_METHODS.get(event.getClass().getName() + '#' + methodName);
            if (method == null) {
                method = event.getClass().getMethod(methodName, parameterTypes);
                EVENT_METHODS.put(event.getClass().getName() + '#' + methodName, method);
            }
            return method.invoke(event, parameters);
        } catch (InvocationTargetException e) {
            throw new IllegalStateException("Failed to call " + methodName + " on " + event.getEventName(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to call " + methodName + " on " + event.getEventName(), e);
        }
    }

    private CanvasCompatibility() {
        // no instances
    }
}
