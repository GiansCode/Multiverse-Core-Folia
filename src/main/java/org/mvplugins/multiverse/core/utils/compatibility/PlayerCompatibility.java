package org.mvplugins.multiverse.core.utils.compatibility;

import org.jetbrains.annotations.Nullable;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.ApiStatus;

import org.mvplugins.multiverse.core.utils.ReflectHelper;
import org.mvplugins.multiverse.core.utils.scheduler.CoreScheduler;

/**
 * Compatibility class for Player methods.
 *
 * @since 5.9
 */
@ApiStatus.AvailableSince("5.9")
public final class PlayerCompatibility {

    private static final boolean HAS_GET_BED_SPAWN_LOCATION_METHOD;
    private static final boolean HAS_GET_RESPAWN_LOCATION_METHOD;
    private static final boolean HAS_GET_UNVALIDATED_RESPAWN_LOCATION_METHOD;

    static {
        HAS_GET_BED_SPAWN_LOCATION_METHOD = ReflectHelper.hasMethod(Player.class, "getBedSpawnLocation");
        HAS_GET_RESPAWN_LOCATION_METHOD = ReflectHelper.hasMethod(Player.class, "getRespawnLocation");
        HAS_GET_UNVALIDATED_RESPAWN_LOCATION_METHOD =
                ReflectHelper.hasMethod(Player.class, "getRespawnLocation", boolean.class);
    }

    /**
     * Gets the respawn location of a player, if available. Uses the newer getRespawnLocation() method for 1.21.4+,
     * and falls back to getBedSpawnLocation() for earlier versions.
     *
     * @param player The player to get the respawn location for.
     * @return The respawn location, or null if not available.
     */
    @ApiStatus.AvailableSince("5.9")
    public static @Nullable Location getRespawnLocation(Player player) {
        if (HAS_GET_UNVALIDATED_RESPAWN_LOCATION_METHOD && CoreScheduler.isRegionizedServer()) {
            // Checking that the bed or respawn anchor is still there reads blocks, which only the thread owning
            // them may do. Whoever teleports there checks the location on that thread instead.
            Location respawnPoint = player.getRespawnLocation(false);
            return respawnPoint == null ? null : respawnPoint.add(0.5, 0, 0.5);
        }
        if (HAS_GET_RESPAWN_LOCATION_METHOD) {
            return player.getRespawnLocation();
        }
        if  (HAS_GET_BED_SPAWN_LOCATION_METHOD) {
            return player.getBedSpawnLocation();
        }
        return null;
    }

    /**
     * Gets the respawn point that the player has set, without checking that the bed or respawn anchor is still
     * there. Unlike {@link #getRespawnLocation(Player)} this does not look at the world, so it only has to be
     * called from the thread that owns the player.
     *
     * @param player The player to get the respawn point of.
     * @return The respawn point, or null if the player has none or the server cannot tell without looking at
     *         the world.
     *
     * @since 5.10
     */
    @ApiStatus.AvailableSince("5.10")
    public static @Nullable Location getRespawnPoint(Player player) {
        if (HAS_GET_UNVALIDATED_RESPAWN_LOCATION_METHOD) {
            return player.getRespawnLocation(false);
        }
        return null;
    }

    /**
     * Finds where a player can stand at their respawn point. Must be called from the thread that owns the blocks
     * around that point.
     *
     * @param player       The player whose respawn point this is.
     * @param respawnPoint The respawn point returned by {@link #getRespawnLocation(Player)}.
     * @return The location to stand at, or null if the bed or respawn anchor is gone.
     *
     * @since 5.10
     */
    @ApiStatus.AvailableSince("5.10")
    public static @Nullable Location validateRespawnLocation(Player player, Location respawnPoint) {
        if (!HAS_GET_UNVALIDATED_RESPAWN_LOCATION_METHOD || CanvasCompatibility.isCanvas()) {
            return respawnPoint;
        }
        return player.getRespawnLocation(true);
    }

    private PlayerCompatibility() {
        throw new UnsupportedOperationException("This is a utility class and cannot be instantiated");
    }
}
