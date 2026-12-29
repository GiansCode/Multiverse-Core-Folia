package org.mvplugins.multiverse.core.listeners;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.dumptruckman.minecraft.util.Logging;
import jakarta.inject.Inject;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.RegisteredListener;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jvnet.hk2.annotations.Service;

import org.mvplugins.multiverse.core.config.CoreConfig;
import org.mvplugins.multiverse.core.dynamiclistener.EventRunnable;
import org.mvplugins.multiverse.core.dynamiclistener.annotations.DefaultEventPriority;
import org.mvplugins.multiverse.core.dynamiclistener.annotations.EventClass;
import org.mvplugins.multiverse.core.dynamiclistener.annotations.EventMethod;
import org.mvplugins.multiverse.core.dynamiclistener.annotations.EventPriorityKey;
import org.mvplugins.multiverse.core.dynamiclistener.annotations.IgnoreIfCancelled;
import org.mvplugins.multiverse.core.teleportation.RespawnLocator;
import org.mvplugins.multiverse.core.teleportation.TeleportEntryHandler;
import org.mvplugins.multiverse.core.teleportation.TeleportEntryHandler.EntryDecision;
import org.mvplugins.multiverse.core.teleportation.TeleportEntryHandler.EntryFee;
import org.mvplugins.multiverse.core.utils.compatibility.CanvasCompatibility;
import org.mvplugins.multiverse.core.utils.compatibility.PlayerCompatibility;
import org.mvplugins.multiverse.core.utils.scheduler.CoreScheduler;
import org.mvplugins.multiverse.core.world.helpers.ConcurrentPlayerWorldTracker;

/**
 * Stands in for the player events that servers with region threading do not fire.
 * <br/>
 * On Folia and its forks a player changing worlds, being teleported by a plugin, going through a portal or
 * respawning does not fire the Bukkit event for it, so {@link MVPlayerListener} never hears about those. What
 * replaces them depends on the server:
 * <ul>
 *     <li>Canvas fires its own events before a teleport, a portal use and a respawn, which are handled here the
 *     same way as the Bukkit ones.</li>
 *     <li>Folia has nothing of the sort. There each player is watched for ending up in another world or coming
 *     back from the dead, and Multiverse acts after the fact: a player who may not be in the world they entered
 *     is sent back, and a player who should respawn elsewhere is moved there.</li>
 * </ul>
 * Entering another world is always noticed by watching the player, as no server has an event for it.
 */
@Service
final class MVRegionizedPlayerListener implements CoreListener {

    /**
     * How close to their respawn point a player has to come back to life for it to count as a bed or anchor spawn.
     */
    private static final double RESPAWN_POINT_DISTANCE_SQUARED = 5 * 5;

    private final CoreScheduler scheduler;
    private final CoreConfig config;
    private final TeleportEntryHandler entryHandler;
    private final RespawnLocator respawnLocator;
    private final MVPlayerListener playerListener;
    private final ConcurrentPlayerWorldTracker playerWorldTracker;
    private final Map<UUID, PlayerWatcher> watchers = new ConcurrentHashMap<>();
    private final Map<Event, List<PendingEntry>> pendingEntries = new ConcurrentHashMap<>();

    @Inject
    MVRegionizedPlayerListener(
            @NotNull CoreScheduler scheduler,
            @NotNull CoreConfig config,
            @NotNull TeleportEntryHandler entryHandler,
            @NotNull RespawnLocator respawnLocator,
            @NotNull MVPlayerListener playerListener,
            @NotNull ConcurrentPlayerWorldTracker playerWorldTracker) {
        this.scheduler = scheduler;
        this.config = config;
        this.entryHandler = entryHandler;
        this.respawnLocator = respawnLocator;
        this.playerListener = playerListener;
        this.playerWorldTracker = playerWorldTracker;
    }

    @EventMethod
    @DefaultEventPriority(EventPriority.MONITOR)
    void playerJoin(PlayerJoinEvent event) {
        if (!scheduler.isRegionized()) {
            return;
        }
        Player player = event.getPlayer();
        PlayerWatcher watcher = new PlayerWatcher(player);
        watchers.put(player.getUniqueId(), watcher);
        scheduler.runForEntityTimer(player, watcher, () -> {
            watchers.remove(player.getUniqueId(), watcher);
            entryHandler.revokeApproval(player);
        }, 1L, 1L);
    }

    @EventMethod
    @DefaultEventPriority(EventPriority.MONITOR)
    @IgnoreIfCancelled
    void playerDeath(PlayerDeathEvent event) {
        PlayerWatcher watcher = watchers.get(event.getEntity().getUniqueId());
        if (watcher != null) {
            watcher.died();
        }
    }

    @EventClass(CanvasCompatibility.TELEPORT_EVENT)
    @EventPriorityKey("mvcore-player-teleport")
    @DefaultEventPriority(EventPriority.HIGHEST)
    @IgnoreIfCancelled
    EventRunnable<?> entityTeleportAsync() {
        return new EventRunnable<Event>() {
            @Override
            public void onEvent(Event event) {
                if (!(event instanceof EntityEvent entityEvent)) {
                    return;
                }
                checkEntry(event, entityEvent.getEntity(), CanvasCompatibility.getTeleportFrom(event).getWorld(),
                        CanvasCompatibility.getTeleportTo(event).getWorld(), config.getTeleportIntercept());
            }
        };
    }

    @EventClass(CanvasCompatibility.TELEPORT_EVENT)
    @DefaultEventPriority(EventPriority.MONITOR)
    EventRunnable<?> commitEntityTeleportAsync() {
        return new EventRunnable<Event>() {
            @Override
            public void onEvent(Event event) {
                commitEntry(event);
            }
        };
    }

    @EventClass(CanvasCompatibility.PORTAL_EVENT)
    @EventPriorityKey("mvcore-player-portal")
    @DefaultEventPriority(EventPriority.HIGH)
    @IgnoreIfCancelled
    EventRunnable<?> entityPortalAsync() {
        return new EventRunnable<Event>() {
            @Override
            public void onEvent(Event event) {
                if (!(event instanceof EntityEvent entityEvent)) {
                    return;
                }
                // On other servers the fee for using a portal is charged by the teleport that follows it.
                checkEntry(event, entityEvent.getEntity(), CanvasCompatibility.getPortalFrom(event),
                        CanvasCompatibility.getPortalTo(event), true, config.getTeleportIntercept());
            }
        };
    }

    @EventClass(CanvasCompatibility.PORTAL_EVENT)
    @DefaultEventPriority(EventPriority.MONITOR)
    EventRunnable<?> commitEntityPortalAsync() {
        return new EventRunnable<Event>() {
            @Override
            public void onEvent(Event event) {
                commitEntry(event);
            }
        };
    }

    @EventClass(CanvasCompatibility.RESPAWN_EVENT)
    @EventPriorityKey("mvcore-player-respawn")
    @DefaultEventPriority(EventPriority.LOW)
    EventRunnable<?> playerRespawnAsync() {
        return new EventRunnable<Event>() {
            @Override
            public void onEvent(Event event) {
                if (!(event instanceof PlayerEvent playerEvent)) {
                    return;
                }
                // The player is in between worlds at this point, so nothing but where they died may be looked at.
                Player player = playerEvent.getPlayer();
                PlayerWatcher watcher = watchers.get(player.getUniqueId());
                if (watcher != null) {
                    watcher.respawning();
                }
                Location respawnLocation = CanvasCompatibility.getRespawnLocation(event);
                respawnLocator.findRespawnLocation(
                                player,
                                player.getWorld(),
                                CanvasCompatibility.isBedSpawn(event),
                                CanvasCompatibility.isAnchorSpawn(event),
                                respawnLocation)
                        .peek(location -> {
                            CanvasCompatibility.setRespawnLocation(event, location);
                            if (watcher != null && respawnLocator.needsSpawnRadius(location)) {
                                watcher.spreadAfterRespawn(location.clone());
                            }
                        });
            }
        };
    }

    private void checkEntry(Event event, Entity entity, @Nullable World from, @Nullable World to, boolean intercept) {
        checkEntry(event, entity, from, to, intercept, intercept);
    }

    /**
     * Vetoes a move into another world that the entity or one of the players riding it may not enter.
     *
     * @param event     The cancellable event for the move.
     * @param entity    The entity being moved.
     * @param from      The world the entity is leaving.
     * @param to        The world the entity is entering.
     * @param intercept Whether the move should be checked if Multiverse did not start it.
     * @param chargeFee Whether an entry fee is owed for the move.
     */
    private void checkEntry(Event event, Entity entity, @Nullable World from, @Nullable World to,
                            boolean intercept, boolean chargeFee) {
        if (from == null || to == null || from.equals(to)) {
            return;
        }
        List<Player> players = new ArrayList<>();
        collectPlayers(entity, players);
        if (players.isEmpty()) {
            return;
        }
        List<PendingEntry> entries = new ArrayList<>();
        for (Player player : players) {
            if (entryHandler.isEntryApproved(player, to)) {
                Logging.finer("Entry of '%s' to world '%s' was checked by the teleporter.",
                        player.getName(), to.getName());
                continue;
            }
            if (!intercept) {
                Logging.finer("Teleport for %s was not initiated by multiverse and teleport intercept is disabled. "
                        + "Ignoring...", player.getName());
                continue;
            }
            EntryDecision decision = entryHandler.checkEntered(player, from, to);
            if (!decision.allowed()) {
                ((Cancellable) event).setCancelled(true);
                return;
            }
            entries.add(new PendingEntry(player, to, chargeFee ? decision.fee() : null));
        }
        if (entries.isEmpty()) {
            return;
        }
        if (isCheckAtMonitor(event)) {
            entries.forEach(PendingEntry::approve);
            return;
        }
        pendingEntries.put(event, entries);
    }

    private void collectPlayers(Entity entity, List<Player> players) {
        if (entity instanceof Player player) {
            players.add(player);
        }
        for (Entity passenger : entity.getPassengers()) {
            collectPlayers(passenger, players);
        }
    }

    private void commitEntry(Event event) {
        List<PendingEntry> entries = pendingEntries.remove(event);
        if (entries != null && !((Cancellable) event).isCancelled()) {
            entries.forEach(PendingEntry::approve);
        }
    }

    private boolean isCheckAtMonitor(Event event) {
        int monitorHandlers = 0;
        for (RegisteredListener listener : event.getHandlers().getRegisteredListeners()) {
            if (listener.getListener() == this && listener.getPriority() == EventPriority.MONITOR) {
                monitorHandlers++;
            }
        }
        return monitorHandlers > 1;
    }

    private final class PendingEntry {
        private final Player player;
        private final World world;
        private final @Nullable EntryFee fee;

        private PendingEntry(Player player, World world, @Nullable EntryFee fee) {
            this.player = player;
            this.world = world;
            this.fee = fee;
        }

        private void approve() {
            // The fee is collected once the player is seen to have arrived.
            entryHandler.approveEntry(player, world, fee);
        }
    }

    /**
     * Notices a player ending up in another world or coming back from the dead. Runs every tick on the thread that
     * owns the player, from when they join until they leave.
     */
    private final class PlayerWatcher implements Runnable {

        private final Player player;
        private final Location location;
        private World world;
        private boolean dead;
        private World diedIn;
        private volatile boolean respawning;
        private boolean nearEndPortal;
        private volatile @Nullable Location spreadFrom;

        private PlayerWatcher(Player player) {
            this.player = player;
            this.location = player.getLocation();
            this.world = player.getWorld();
            this.dead = player.isDead();
            this.diedIn = world;
        }

        /**
         * Called when the player dies, as they can be back alive before this gets to see them dead.
         */
        private void died() {
            if (!dead) {
                dead = true;
                diedIn = player.getWorld();
            }
        }

        /**
         * Called when the server is respawning the player, which also happens alive when leaving the End.
         */
        private void respawning() {
            respawning = true;
        }

        private void spreadAfterRespawn(Location location) {
            spreadFrom = location;
        }

        @Override
        public void run() {
            if (player.isDead()) {
                died();
                return;
            }

            World currentWorld = player.getWorld();
            if (!dead && !currentWorld.equals(world) && (respawning || nearEndPortal)) {
                dead = true;
                diedIn = world;
            }
            respawning = false;
            if (dead) {
                dead = false;
                nearEndPortal = false;
                boolean changedWorld = !currentWorld.equals(world);
                world = currentWorld;
                player.getLocation(location);
                entryHandler.revokeApproval(player);
                if (changedWorld) {
                    playerWorldTracker.updatePlayerWorld(player);
                    playerListener.handleGameModeAndFlight(player, currentWorld);
                }
                Location spread = spreadFrom;
                spreadFrom = null;
                if (!CanvasCompatibility.hasRespawnEvent()) {
                    moveToRespawnLocation();
                } else if (spread != null && currentWorld.equals(spread.getWorld())
                        && scheduler.isOwnedByCurrentThread(spread)) {
                    Location spreadLocation = respawnLocator.spreadAroundSpawn(spread);
                    if (!spreadLocation.equals(spread)) {
                        teleportApproved(spreadLocation);
                    }
                }
                return;
            }

            if (!currentWorld.equals(world)) {
                World previousWorld = world;
                world = currentWorld;
                enteredWorld(previousWorld, location.clone(), currentWorld);
            }
            player.getLocation(location);
            nearEndPortal = !CanvasCompatibility.hasRespawnEvent()
                    && currentWorld.getEnvironment() == World.Environment.THE_END
                    && isNearEndPortal(location);
        }

        private boolean isNearEndPortal(Location at) {
            if (!Bukkit.isOwnedByCurrentRegion(at, 1)) {
                return false;
            }
            World atWorld = at.getWorld();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    int x = at.getBlockX() + dx;
                    int z = at.getBlockZ() + dz;
                    if (atWorld.getBlockAt(x, at.getBlockY(), z).getType() == Material.END_PORTAL
                            || atWorld.getBlockAt(x, at.getBlockY() - 1, z).getType() == Material.END_PORTAL) {
                        return true;
                    }
                }
            }
            return false;
        }

        private void enteredWorld(World from, Location cameFrom, World to) {
            Logging.finer("Player '%s' went from world '%s' to '%s'.", player.getName(), from.getName(), to.getName());
            playerWorldTracker.updatePlayerWorld(player);
            if (!entryHandler.completeApprovedEntry(player, to) && mustCheckEntryAfterwards()) {
                EntryDecision decision = entryHandler.checkEntry(player, player, from, to);
                if (!decision.allowed()) {
                    sendBack(cameFrom);
                    return;
                }
                if (decision.fee() != null) {
                    entryHandler.collect(decision.fee());
                }
            }
            playerListener.handleGameModeAndFlight(player, to);
        }

        /**
         * Whether the server moved the player without giving Multiverse the chance to veto it.
         */
        private boolean mustCheckEntryAfterwards() {
            return !(CanvasCompatibility.hasTeleportEvent() && CanvasCompatibility.hasPortalEvent());
        }

        private void sendBack(Location cameFrom) {
            if (cameFrom.getWorld() == null) {
                // The world they came from is gone, and there is nowhere better to put them.
                Logging.warning("Player '%s' may not be in world '%s', but the world they came from is no longer"
                        + " loaded.", player.getName(), world.getName());
                return;
            }
            Logging.fine("Sending player '%s' back to world '%s'.", player.getName(), cameFrom.getWorld().getName());
            teleportApproved(cameFrom);
        }

        /**
         * For servers without a respawn event, where the player can only be moved after they have respawned.
         */
        private void moveToRespawnLocation() {
            Location respawnedAt = player.getLocation();
            Location respawnPoint = PlayerCompatibility.getRespawnPoint(player);
            boolean atRespawnPoint = respawnPoint != null
                    && respawnedAt.getWorld().equals(respawnPoint.getWorld())
                    && respawnedAt.distanceSquared(respawnPoint) <= RESPAWN_POINT_DISTANCE_SQUARED;
            Material respawnBlock = atRespawnPoint && scheduler.isOwnedByCurrentThread(respawnPoint)
                    ? respawnPoint.getBlock().getType() : Material.AIR;
            respawnLocator.findRespawnLocation(
                            player,
                            diedIn,
                            Tag.BEDS.isTagged(respawnBlock),
                            respawnBlock == Material.RESPAWN_ANCHOR,
                            respawnedAt)
                    .peek(destination -> {
                        if (!respawnLocator.needsSpawnRadius(destination)) {
                            teleportApproved(destination);
                            return;
                        }
                        destination.getWorld().getChunkAtAsync(destination).whenComplete((chunk, throwable) -> {
                            if (throwable != null) {
                                scheduler.executeForEntity(player, () -> teleportApproved(destination), null);
                                return;
                            }
                            scheduler.executeAtLocation(destination, () -> {
                                Location spread = respawnLocator.spreadAroundSpawn(destination);
                                scheduler.executeForEntity(player, () -> teleportApproved(spread), null);
                            });
                        });
                    });
        }

        /**
         * Teleports the player somewhere Multiverse decided they have to be, which is not subject to entry checks.
         */
        private void teleportApproved(Location destination) {
            boolean changesWorld = !destination.getWorld().equals(player.getWorld());
            if (changesWorld) {
                entryHandler.approveEntry(player, destination.getWorld(), null);
            }
            player.teleportAsync(destination).whenComplete((success, throwable) -> {
                if (Boolean.TRUE.equals(success)) {
                    return;
                }
                if (changesWorld) {
                    entryHandler.revokeApproval(player);
                }
                Logging.warning("Failed to move player '%s' to %s.", player.getName(), destination);
            });
        }
    }
}
