package org.mvplugins.multiverse.core.teleportation;

import java.util.Objects;

import com.dumptruckman.minecraft.util.Logging;
import io.vavr.control.Option;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jvnet.hk2.annotations.Service;

import org.mvplugins.multiverse.core.config.CoreConfig;
import org.mvplugins.multiverse.core.event.MVRespawnEvent;
import org.mvplugins.multiverse.core.utils.scheduler.CoreScheduler;
import org.mvplugins.multiverse.core.world.LoadedMultiverseWorld;
import org.mvplugins.multiverse.core.world.WorldManager;
import org.mvplugins.multiverse.core.world.helpers.DimensionFinder;

/**
 * Decides where a player respawns after dying in a Multiverse world.
 */
@ApiStatus.Internal
@Service
public final class RespawnLocator {

    private final CoreConfig config;
    private final Provider<WorldManager> worldManagerProvider;
    private final DimensionFinder dimensionFinder;
    private final SpawnRadiusLocator spawnRadiusLocator;
    private final PluginManager pluginManager;
    private final CoreScheduler scheduler;

    @Inject
    RespawnLocator(
            @NotNull CoreConfig config,
            @NotNull Provider<WorldManager> worldManagerProvider,
            @NotNull DimensionFinder dimensionFinder,
            @NotNull SpawnRadiusLocator spawnRadiusLocator,
            @NotNull PluginManager pluginManager,
            @NotNull CoreScheduler scheduler) {
        this.config = config;
        this.worldManagerProvider = worldManagerProvider;
        this.dimensionFinder = dimensionFinder;
        this.spawnRadiusLocator = spawnRadiusLocator;
        this.pluginManager = pluginManager;
        this.scheduler = scheduler;
    }

    /**
     * Finds the location that Multiverse wants a player to respawn at instead of where the server puts them.
     *
     * @param player                 The player that is respawning.
     * @param diedIn                 The world the player died in.
     * @param bedSpawn               Whether the server is respawning the player at their bed.
     * @param anchorSpawn            Whether the server is respawning the player at their respawn anchor.
     * @param defaultRespawnLocation Where the server is respawning the player.
     * @return The location to respawn at instead, or empty to leave the respawn to the server.
     */
    public @NotNull Option<Location> findRespawnLocation(
            @NotNull Player player,
            @NotNull World diedIn,
            boolean bedSpawn,
            boolean anchorSpawn,
            @NotNull Location defaultRespawnLocation) {
        LoadedMultiverseWorld mvWorld = worldManagerProvider.get().getLoadedWorld(diedIn).getOrNull();
        if (mvWorld == null) {
            Logging.finer("Player '%s' died in a world that is not managed by Multiverse.", player.getName());
            return Option.none();
        }

        if (mvWorld.getBedRespawn() && bedSpawn) {
            Logging.fine("Spawning %s at their bed.", player.getName());
            return Option.none();
        }

        if (mvWorld.getAnchorRespawn() && anchorSpawn) {
            Logging.fine("Spawning %s at their anchor.", player.getName());
            return Option.none();
        }

        return getRespawnWorld(mvWorld)
                .onEmpty(() -> Logging.fine("No respawn-world determined for world '%s'.", mvWorld.getName()))
                .flatMap(respawnWorld -> {
                    Logging.finer("Using respawn-world '%s' for world '%s'.", respawnWorld.getName(), mvWorld.getName());
                    return getMostAccurateRespawnLocation(respawnWorld, defaultRespawnLocation)
                            .onEmpty(() -> Logging.finer("No accurate respawn-location determined for world '%s'.",
                                    mvWorld.getName()));
                })
                .flatMap(newRespawnLocation -> {
                    MVRespawnEvent respawnEvent = new MVRespawnEvent(newRespawnLocation, player);
                    pluginManager.callEvent(respawnEvent);
                    if (respawnEvent.isCancelled()) {
                        Logging.fine("Player '%s' cancelled their respawn event.", player.getName());
                        return Option.none();
                    }
                    Logging.fine("Overriding respawn location for player '%s' to '%s'.",
                            player.getName(), respawnEvent.getRespawnLocation());
                    return Option.of(respawnEvent.getRespawnLocation());
                });
    }

    private Option<LoadedMultiverseWorld> getRespawnWorld(LoadedMultiverseWorld mvWorld) {
        WorldManager worldManager = worldManagerProvider.get();
        if (!mvWorld.getRespawnWorldName().isEmpty()) {
            Logging.finer("Using configured respawn-world for world '%s'.", mvWorld.getName());
            return worldManager.getLoadedWorld(mvWorld.getRespawnWorldName())
                    .onEmpty(() -> {
                        Logging.warning("World '%s' has respawn-world property of '%s' that does not exist!",
                                mvWorld.getName(), mvWorld.getRespawnWorldName());
                    });
        } else if (!dimensionFinder.isOverworld(mvWorld) && config.getDefaultRespawnInOverworld()) {
            Logging.finer("Defaulting to overworld for world '%s'.", mvWorld.getName());
            return dimensionFinder.getOverworldWorld(mvWorld).flatMap(worldManager::getLoadedWorld)
                    .onEmpty(() -> {
                        Logging.warning("World '%s' has no overworld to teleport to!",
                                mvWorld.getName());
                    });
        } else if (config.getDefaultRespawnWithinSameWorld()) {
            Logging.finer("Defaulting to same world for world '%s'.", mvWorld.getName());
            return Option.of(mvWorld);
        }
        return Option.none();
    }

    private Option<Location> getMostAccurateRespawnLocation(LoadedMultiverseWorld mvWorld, Location defaultRespawnLocation) {
        if (!config.getEnforceRespawnAtWorldSpawn() && Objects.equals(defaultRespawnLocation.getWorld(), mvWorld.getBukkitWorld().getOrNull())) {
            Logging.fine("Respawn location is within same world as respawn-world, not overriding.");
            return Option.none();
        }

        // Spreading players around the spawn looks at blocks, which only the thread ticking them may do.
        if (config.getApplyRespawnRadius() && scheduler.isOwnedByCurrentThread(mvWorld.getSpawnLocation())) {
            return Option.of(spawnRadiusLocator.getLocationWithinSpawnRadius(mvWorld));
        }
        return Option.of(mvWorld.getSpawnLocation());
    }

    /**
     * Whether the respawn location was left at the world spawn because the blocks around it could not be looked
     * at, so that {@link #spreadAroundSpawn(Location)} has to be applied once the player is there.
     *
     * @param respawnLocation The location returned by {@link #findRespawnLocation}.
     * @return True if the respawn radius still has to be applied.
     */
    public boolean needsSpawnRadius(@NotNull Location respawnLocation) {
        return config.getApplyRespawnRadius() && !scheduler.isOwnedByCurrentThread(respawnLocation);
    }

    /**
     * Spreads a respawn location around the spawn of its world. Must be called from the thread that owns the
     * blocks there.
     *
     * @param respawnLocation The location to spread.
     * @return The spread location.
     */
    public @NotNull Location spreadAroundSpawn(@NotNull Location respawnLocation) {
        return worldManagerProvider.get().getLoadedWorld(respawnLocation.getWorld())
                .filter(world -> world.getSpawnLocation().equals(respawnLocation))
                .map(spawnRadiusLocator::getLocationWithinSpawnRadius)
                .getOrElse(respawnLocation);
    }
}
