/******************************************************************************
 * Multiverse 2 Copyright (c) the Multiverse Team 2011.                       *
 * Multiverse 2 is licensed under the BSD License.                            *
 * For more information please check the README.md file included              *
 * with this project.                                                         *
 ******************************************************************************/

package org.mvplugins.multiverse.core.listeners;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import com.dumptruckman.minecraft.util.Logging;
import io.vavr.control.Option;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.RegisteredListener;
import org.jvnet.hk2.annotations.Service;

import org.mvplugins.multiverse.core.command.MVCommandManager;
import org.mvplugins.multiverse.core.config.CoreConfig;
import org.mvplugins.multiverse.core.destination.DestinationInstance;
import org.mvplugins.multiverse.core.destination.DestinationsProvider;
import org.mvplugins.multiverse.core.dynamiclistener.annotations.DefaultEventPriority;
import org.mvplugins.multiverse.core.dynamiclistener.annotations.EventMethod;
import org.mvplugins.multiverse.core.dynamiclistener.annotations.EventPriorityKey;
import org.mvplugins.multiverse.core.dynamiclistener.annotations.IgnoreIfCancelled;
import org.mvplugins.multiverse.core.locale.PluginLocales;
import org.mvplugins.multiverse.core.permissions.CorePermissionsChecker;
import org.mvplugins.multiverse.core.teleportation.AsyncSafetyTeleporter;
import org.mvplugins.multiverse.core.teleportation.BlockSafety;
import org.mvplugins.multiverse.core.teleportation.RespawnLocator;
import org.mvplugins.multiverse.core.teleportation.TeleportEntryHandler;
import org.mvplugins.multiverse.core.teleportation.TeleportEntryHandler.EntryDecision;
import org.mvplugins.multiverse.core.teleportation.TeleportEntryHandler.EntryFee;
import org.mvplugins.multiverse.core.teleportation.TeleportQueue;
import org.mvplugins.multiverse.core.utils.result.ResultChain;
import org.mvplugins.multiverse.core.utils.scheduler.CoreScheduler;
import org.mvplugins.multiverse.core.world.LoadedMultiverseWorld;
import org.mvplugins.multiverse.core.world.MultiverseWorld;
import org.mvplugins.multiverse.core.world.WorldManager;
import org.mvplugins.multiverse.core.world.entrycheck.WorldEntryCheckerProvider;
import org.mvplugins.multiverse.core.world.helpers.EnforcementHandler;

/**
 * Multiverse's Listener for players.
 */
@Service
final class MVPlayerListener implements CoreListener {
    private final CoreConfig config;
    private final Provider<WorldManager> worldManagerProvider;
    private final BlockSafety blockSafety;
    private final Server server;
    private final TeleportQueue teleportQueue;
    private final WorldEntryCheckerProvider worldEntryCheckerProvider;
    private final Provider<MVCommandManager> commandManagerProvider;
    private final DestinationsProvider destinationsProvider;
    private final EnforcementHandler enforcementHandler;
    private final CorePermissionsChecker corePermissionsChecker;
    private final AsyncSafetyTeleporter asyncSafetyTeleporter;
    private final RespawnLocator respawnLocator;
    private final TeleportEntryHandler entryHandler;
    private final CoreScheduler scheduler;
    private final Map<PlayerTeleportEvent, EntryFee> pendingEntryFees = new ConcurrentHashMap<>();

    @Inject
    MVPlayerListener(
            CoreConfig config,
            Provider<WorldManager> worldManagerProvider,
            BlockSafety blockSafety,
            Server server,
            TeleportQueue teleportQueue,
            WorldEntryCheckerProvider worldEntryCheckerProvider,
            Provider<MVCommandManager> commandManagerProvider,
            DestinationsProvider destinationsProvider,
            EnforcementHandler enforcementHandler,
            CorePermissionsChecker corePermissionsChecker,
            AsyncSafetyTeleporter asyncSafetyTeleporter,
            RespawnLocator respawnLocator,
            TeleportEntryHandler entryHandler,
            CoreScheduler scheduler) {
        this.config = config;
        this.worldManagerProvider = worldManagerProvider;
        this.blockSafety = blockSafety;
        this.server = server;
        this.teleportQueue = teleportQueue;
        this.worldEntryCheckerProvider = worldEntryCheckerProvider;
        this.commandManagerProvider = commandManagerProvider;
        this.destinationsProvider = destinationsProvider;
        this.enforcementHandler = enforcementHandler;
        this.corePermissionsChecker = corePermissionsChecker;
        this.asyncSafetyTeleporter = asyncSafetyTeleporter;
        this.respawnLocator = respawnLocator;
        this.entryHandler = entryHandler;
        this.scheduler = scheduler;
    }

    private WorldManager getWorldManager() {
        return worldManagerProvider.get();
    }

    private MVCommandManager getCommandManager() {
        return commandManagerProvider.get();
    }

    private PluginLocales getLocales() {
        return getCommandManager().getLocales();
    }

    /**
     * This method is called when a player respawns.
     *
     * @param event The Event that was fired.
     */
    @EventMethod
    @EventPriorityKey("mvcore-player-respawn")
    @DefaultEventPriority(EventPriority.LOW)
    void playerRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        respawnLocator.findRespawnLocation(
                        player, player.getWorld(), event.isBedSpawn(), event.isAnchorSpawn(), event.getRespawnLocation())
                .peek(event::setRespawnLocation);
    }

    @EventMethod
    // TODO: Consider if this key is needed anymore, need to remove from config.yml as well
    @EventPriorityKey("mvcore-player-spawn-location")
    void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (player.hasPlayedBefore()) {
            handleJoinLocation(player);
        } else {
            handleFirstSpawn(player);
        }
        handleGameModeAndFlight(player, player.getWorld());
    }

    private void handleFirstSpawn(Player player) {
        if (!config.getFirstSpawnOverride()) {
            Logging.finer("FirstSpawnOverride is disabled");
            // User has disabled the feature in config
            return;
        }
        Logging.fine("Moving NEW player to(firstspawnoverride): %s", config.getFirstSpawnLocation());
        destinationsProvider.parseDestination(config.getFirstSpawnLocation())
                .peek(destination -> teleportToDestinationOnJoin(player, destination))
                .onFailure(failure -> {
                    Logging.warning("Invalid destination in FirstSpawnLocation in config: %s");
                    Logging.warning(failure.getFailureMessage().formatted(getLocales()));
                });
    }

    private void handleJoinLocation(Player player) {
        if (!config.getEnableJoinDestination()) {
            Logging.finer("JoinDestination is disabled");
            // User has disabled the feature in config
            return;
        }
        if (config.getJoinDestination().isBlank()) {
            Logging.warning("Joindestination is enabled but no destination has been specified in config!");
            return;
        }
        if (corePermissionsChecker.hasJoinLocationBypassPermission(player)) {
            Logging.finer("Player %s has bypass permission for JoinDestination", player.getName());
            return;
        }
        Logging.finer("JoinDestination is " + config.getJoinDestination());
        destinationsProvider.parseDestination(config.getJoinDestination())
                .peek(destination -> teleportToDestinationOnJoin(player, destination))
                .onFailure(failure -> {
                    Logging.warning("Invalid destination in JoinDestination in config: %s");
                    Logging.warning(failure.getFailureMessage().formatted(getLocales()));
                });
    }

    private void teleportToDestinationOnJoin(Player player, DestinationInstance<?, ?> destination) {
        if (scheduler.isRegionized()) {
            // A regionized server is not done placing the player in the world while they are joining.
            scheduler.runForEntityLater(player, () -> doTeleportToDestinationOnJoin(player, destination), null, 1L);
            return;
        }
        doTeleportToDestinationOnJoin(player, destination);
    }

    private void doTeleportToDestinationOnJoin(Player player, DestinationInstance<?, ?> destination) {
        asyncSafetyTeleporter.to(destination).passengerMode(config.getPassengerMode()).teleportSingle(player)
                .onSuccess(result -> Logging.fine("Player %s has been teleported on join",
                        player.getName()))
                .onFailure(failure -> Logging.warning("Failed to teleport player %s on join: %s",
                        player.getName(), failure.get(0)));
    }

    /**
     * This method is called when a player changes worlds.
     * @param event The Event that was fired.
     */
    @EventMethod
    @EventPriorityKey("mvcore-player-changed-world")
    @DefaultEventPriority(EventPriority.NORMAL)
    void playerChangedWorld(PlayerChangedWorldEvent event) {
        this.handleGameModeAndFlight(event.getPlayer(), event.getPlayer().getWorld());
    }

    /**
     * This method is called when a player teleports anywhere.
     * @param event The Event that was fired.
     */
    @EventMethod
    @EventPriorityKey("mvcore-player-teleport")
    @DefaultEventPriority(EventPriority.HIGHEST)
    void playerTeleport(PlayerTeleportEvent event) {
        Player teleportee = event.getPlayer();

        if (event.isCancelled()) {
            Logging.finer("Teleport event for player '" + teleportee.getName() + "' was already cancelled.");
            return;
        }

        Logging.finer("Got teleport event for player '"
                + teleportee.getName() + "' with cause '" + event.getCause() + "'");

        Location fromLocation = event.getFrom();
        if (fromLocation == null || fromLocation.getWorld() == null) { // should never be null, but just in case
            Logging.finer("Teleport event for player '" + teleportee.getName() + "' has null from-location or world.");
            return;
        }

        Location toLocation = event.getTo();
        if (toLocation == null || toLocation.getWorld() == null) { // may be null on spigot
            Logging.finer("Teleport event for player '" + teleportee.getName() + "' has null to-location or world.");
            return;
        }

        Option<String> teleporterName = teleportQueue.popFromQueue(teleportee.getName());
        CommandSender teleporter = teleporterName.map(name -> {
            if (name.equalsIgnoreCase("CONSOLE")) {
                Logging.finer("We know the teleporter is the console! Magical!");
                return this.server.getConsoleSender();
            }
            return this.server.getPlayerExact(teleporterName.get());
        }).getOrNull();

        if (teleporter == null) {
            if (!config.getTeleportIntercept()) {
                Logging.finer("Teleport for %s was not initiated by multiverse and " +
                        "teleport intercept is disabled. Ignoring...", teleportee.getName());
                return;
            }
            Logging.finer("Unknown teleporter for teleport for %s. Using player as teleporter.", teleportee.getName());
            teleporter = teleportee;
        }

        Logging.finer("Teleporter %s is teleporting %s from %s to %s", teleporter.getName(), teleportee.getName(),
                fromLocation, toLocation);

        if (scheduler.isRegionized() && entryHandler.isEntryApproved(teleportee, toLocation.getWorld())) {
            return;
        }

        EntryDecision decision = entryHandler.checkEntry(
                teleporter, teleportee, fromLocation.getWorld(), toLocation.getWorld());
        if (!decision.allowed()) {
            event.setCancelled(true);
            return;
        }
        EntryFee fee = decision.fee();
        if (fee == null) {
            if (scheduler.isRegionized() && !fromLocation.getWorld().equals(toLocation.getWorld())) {
                entryHandler.approveEntry(teleportee, toLocation.getWorld(), null);
            }
            return;
        }
        if (isTeleportCheckAtMonitor()) {
            // No handler may cancel the teleport after this one anymore.
            settleEntryFee(event, fee);
            return;
        }
        pendingEntryFees.put(event, fee);
    }

    /**
     * Collects the entry fee once every other plugin had the chance to cancel or redirect the teleport.
     * @param event The Event that was fired.
     */
    @EventMethod
    @DefaultEventPriority(EventPriority.MONITOR)
    void collectEntryFee(PlayerTeleportEvent event) {
        EntryFee fee = pendingEntryFees.remove(event);
        if (fee != null) {
            settleEntryFee(event, fee);
        }
    }

    private void settleEntryFee(PlayerTeleportEvent event, EntryFee fee) {
        Location toLocation = event.getTo();
        if (event.isCancelled() || toLocation == null || !fee.destination().equals(toLocation.getWorld())) {
            Logging.finer("Not collecting the entry fee for world '%s' as the teleport was cancelled or redirected.",
                    fee.destination().getName());
            return;
        }
        if (scheduler.isRegionized()) {
            // The world change is noticed afterwards, and the fee is collected once the player has arrived.
            entryHandler.approveEntry(event.getPlayer(), fee.destination(), fee);
            return;
        }
        entryHandler.collect(fee);
    }

    /**
     * Whether {@link #playerTeleport} itself runs at MONITOR priority, where it may run after
     * {@link #collectEntryFee}.
     */
    private boolean isTeleportCheckAtMonitor() {
        int monitorHandlers = 0;
        for (RegisteredListener listener : PlayerTeleportEvent.getHandlerList().getRegisteredListeners()) {
            if (listener.getListener() == this && listener.getPriority() == EventPriority.MONITOR) {
                monitorHandlers++;
            }
        }
        return monitorHandlers > 1;
    }

    /**
     * This method is called to adjust the portal location to the actual portal location (and not
     * right outside of it.
     * @param event The Event that was fired.
     */
    @EventMethod
    @DefaultEventPriority(EventPriority.LOWEST)
    @IgnoreIfCancelled
    void playerPortalCheck(PlayerPortalEvent event) {
        Location fromLocation = event.getFrom();
        if (fromLocation == null || fromLocation.getWorld() == null) {
            Logging.warning("PlayerPortalEvent's from world is null!");
            return;
        }
        if (fromLocation.getWorld().getBlockAt(fromLocation).getType() == Material.NETHER_PORTAL) {
            return;
        }

        // Player was actually outside of the portal, adjust the from location
        Location newLocation = blockSafety.findPortalBlockNextTo(fromLocation);
        if (newLocation != null) {
            event.setFrom(newLocation);
        }
    }

    /**
     * This method is called when a player actually portals via a vanilla style portal.
     * @param event The Event that was fired.
     */
    @EventMethod
    @EventPriorityKey("mvcore-player-portal")
    @DefaultEventPriority(EventPriority.HIGH)
    @IgnoreIfCancelled
    void playerPortal(PlayerPortalEvent event) {
        Location fromLocation = event.getFrom();
        if (fromLocation == null || fromLocation.getWorld() == null) { // should never be null, but just in case
            Logging.finer("PlayerPortalEvent's from world is null!");
            return;
        }

        Location toLocation = event.getTo();
        if (toLocation == null || toLocation.getWorld() == null) { // may be null on spigot
            Logging.finer("PlayerPortalEvent's to world is null!");
            return;
        }
        if (config.isUsingCustomPortalSearch()) {
            event.setSearchRadius(config.getCustomPortalSearchRadius());
        }
        if (Objects.equals(fromLocation.getWorld(), toLocation.getWorld())) {
            // The player is Portaling to the same world.
            Logging.finer("Player '" + event.getPlayer().getName() + "' is portaling to the same world.");
            return;
        }

        MultiverseWorld fromWorld = getWorldManager().getLoadedWorld(fromLocation.getWorld()).getOrNull();
        LoadedMultiverseWorld toWorld = getWorldManager().getLoadedWorld(toLocation.getWorld()).getOrNull();
        if (toWorld == null) {
            Logging.fine("Player '" + event.getPlayer().getName() + "' is portaling to world '"
                    + toLocation.getWorld().getName() + "' which is not managed by Multiverse-Core.  No further "
                    + "actions will be taken by Multiverse-Core.");
            return;
        }
        ResultChain entryResult = worldEntryCheckerProvider.forSender(event.getPlayer()).canEnterWorld(fromWorld, toWorld)
                .onFailure(results -> {
                    event.setCancelled(true);
                    getCommandManager().getCommandIssuer(event.getPlayer()).sendError(results.getLastResultMessage());
                });

        Logging.fine("Teleport result: %s", entryResult);
    }

    /**
     * Handles the gamemode for the specified {@link Player}. Delays the enforcement if configured to do so
     * to ensure multiverse has final say over other plugins changing gamemodes.
     *
     * @param player The {@link Player}.
     * @param world  The {@link World} the player is supposed to be in.
     */
    void handleGameModeAndFlight(final Player player, World world) {
        if (config.getGamemodeAndFlightEnforceDelay() <= 0) {
            doGameModeAndFlightEnforcement(player, world);
            return;
        }
        scheduler.runForEntityLater(
                player,
                () -> doGameModeAndFlightEnforcement(player, world),
                null,
                config.getGamemodeAndFlightEnforceDelay()
        );
    }

    private void doGameModeAndFlightEnforcement(Player player, World world) {
        if (!player.isOnline() || !player.getWorld().equals(world)) {
            Logging.finer("Player %s is no longer online or not in the expected world '%s'", player.getName(), world.getName());
            return;
        }
        Logging.finer("Handling gamemode and flight for player %s in world '%s'", player.getName(), world.getName());
        enforcementHandler.handleFlightEnforcement(player);
        enforcementHandler.handleGameModeEnforcement(player);
    }
}
