package org.mvplugins.multiverse.core.world.entity;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

import jakarta.inject.Inject;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.SpawnCategory;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jvnet.hk2.annotations.Service;

import org.mvplugins.multiverse.core.utils.scheduler.CoreScheduler;
import org.mvplugins.multiverse.core.world.LoadedMultiverseWorld;

/**
 * Removes entities from worlds.
 * <br/>
 * On servers with region threading no thread can see every entity of a world, so the entities are removed by the
 * regions that own them after the methods here have returned. The methods returning an {@code int} then report 0,
 * use the ones returning a future to know how many entities were removed.
 */
@Service
public final class EntityPurger {

    private final CoreScheduler scheduler;

    @Inject
    EntityPurger(@NotNull CoreScheduler scheduler) {
        this.scheduler = scheduler;
    }

    public int purgeEntities(LoadedMultiverseWorld world) {
        return purgeEntitiesWithCondition(world, entity -> !world.getEntitySpawnConfig().shouldAllowSpawn(entity));
    }

    public int purgeEntities(LoadedMultiverseWorld world, SpawnCategory spawnCategory) {
        return purgeEntitiesWithCondition(world, entity -> entity.getSpawnCategory().equals(spawnCategory));
    }

    public int purgeEntities(LoadedMultiverseWorld world, SpawnCategory... spawnCategories) {
        Set<SpawnCategory> spawnCategoriesSet = Set.of(spawnCategories);
        return purgeEntitiesWithCondition(world, entity -> spawnCategoriesSet.contains(entity.getSpawnCategory()));
    }

    public int purgeAllEntities(LoadedMultiverseWorld world) {
        return purgeEntitiesWithCondition(world, entity -> true);
    }

    /**
     * Removes the entities that the spawn config of the world does not allow, and reports how many were removed
     * once that is known. Unlike {@link #purgeEntities(LoadedMultiverseWorld)} the count is also correct on
     * servers with region threading.
     *
     * @param world The world to remove entities from.
     * @return The number of entities removed.
     *
     * @since 5.10
     */
    @ApiStatus.AvailableSince("5.10")
    public @NotNull CompletableFuture<Integer> purgeEntitiesAsync(@NotNull LoadedMultiverseWorld world) {
        return purgeEntitiesWithConditionAsync(
                world, entity -> !world.getEntitySpawnConfig().shouldAllowSpawn(entity));
    }

    /**
     * Removes the entities of the given spawn categories, and reports how many were removed once that is known.
     * Unlike {@link #purgeEntities(LoadedMultiverseWorld, SpawnCategory...)} the count is also correct on servers
     * with region threading.
     *
     * @param world           The world to remove entities from.
     * @param spawnCategories The spawn categories to remove.
     * @return The number of entities removed.
     *
     * @since 5.10
     */
    @ApiStatus.AvailableSince("5.10")
    public @NotNull CompletableFuture<Integer> purgeEntitiesAsync(
            @NotNull LoadedMultiverseWorld world, @NotNull SpawnCategory... spawnCategories) {
        Set<SpawnCategory> spawnCategoriesSet = Set.of(spawnCategories);
        return purgeEntitiesWithConditionAsync(
                world, entity -> spawnCategoriesSet.contains(entity.getSpawnCategory()));
    }

    /**
     * Removes all entities other than players, and reports how many were removed once that is known. Unlike
     * {@link #purgeAllEntities(LoadedMultiverseWorld)} the count is also correct on servers with region threading.
     *
     * @param world The world to remove entities from.
     * @return The number of entities removed.
     *
     * @since 5.10
     */
    @ApiStatus.AvailableSince("5.10")
    public @NotNull CompletableFuture<Integer> purgeAllEntitiesAsync(@NotNull LoadedMultiverseWorld world) {
        return purgeEntitiesWithConditionAsync(world, entity -> true);
    }

    private int purgeEntitiesWithCondition(LoadedMultiverseWorld world, Predicate<Entity> condition) {
        return purgeEntitiesWithConditionAsync(world, condition).getNow(0);
    }

    private CompletableFuture<Integer> purgeEntitiesWithConditionAsync(
            LoadedMultiverseWorld world, Predicate<Entity> condition) {
        World bukkitWorld = world.getBukkitWorld().getOrNull();
        if (bukkitWorld == null) {
            return CompletableFuture.completedFuture(0);
        }
        if (!scheduler.isRegionized()) {
            return CompletableFuture.completedFuture(purge(bukkitWorld.getEntities(), condition));
        }

        // No thread can see every entity of a world, so have each region go through its own chunks.
        List<CompletableFuture<Integer>> chunkPurges = new ArrayList<>();
        for (Chunk chunk : bukkitWorld.getLoadedChunks()) {
            CompletableFuture<Integer> chunkPurge = new CompletableFuture<>();
            chunkPurges.add(chunkPurge);
            Location chunkLocation = new Location(bukkitWorld, (chunk.getX() << 4) + 8, 0, (chunk.getZ() << 4) + 8);
            scheduler.executeAtLocation(chunkLocation, () -> {
                try {
                    chunkPurge.complete(chunk.isLoaded() ? purge(List.of(chunk.getEntities()), condition) : 0);
                } catch (Throwable throwable) {
                    chunkPurge.complete(0);
                    throw throwable;
                }
            });
        }
        return CompletableFuture.allOf(chunkPurges.toArray(CompletableFuture[]::new))
                .thenApply(ignore -> chunkPurges.stream().mapToInt(CompletableFuture::join).sum());
    }

    private int purge(List<Entity> entities, Predicate<Entity> condition) {
        int purged = 0;
        for (Entity entity : entities) {
            if (!(entity instanceof Player) && condition.test(entity)) {
                entity.remove();
                purged++;
            }
        }
        return purged;
    }
}
