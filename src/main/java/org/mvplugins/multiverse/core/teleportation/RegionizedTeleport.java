package org.mvplugins.multiverse.core.teleportation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.dumptruckman.minecraft.util.Logging;
import io.vavr.control.Either;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import org.mvplugins.multiverse.core.destination.DestinationInstance;
import org.mvplugins.multiverse.core.destination.core.BedDestinationInstance;
import org.mvplugins.multiverse.core.destination.core.RespawnDestinationInstance;
import org.mvplugins.multiverse.core.teleportation.TeleportEntryHandler.EntryDecision;
import org.mvplugins.multiverse.core.teleportation.TeleportEntryHandler.EntryFee;
import org.mvplugins.multiverse.core.utils.compatibility.PlayerCompatibility;
import org.mvplugins.multiverse.core.utils.result.Attempt;
import org.mvplugins.multiverse.core.utils.scheduler.CoreScheduler;

/**
 * A single teleport on a server with region threading.
 * <br/>
 * There the teleportee, the destination blocks and whoever pays for the teleport can each be ticked by a different
 * thread, and the server does not fire a teleport event that could veto the teleport. So every step hops to the
 * thread owning what it touches, and the world entry check runs here instead of in a listener:
 * <ol>
 *     <li>teleportee thread: resolve the destination</li>
 *     <li>destination thread: find a safe location, with the chunk loaded</li>
 *     <li>teleporter thread: check world entry</li>
 *     <li>teleportee thread: sort out vehicle and passengers, then teleport</li>
 *     <li>teleporter thread: collect the entry fee, only now that the teleport went through</li>
 * </ol>
 */
final class RegionizedTeleport {

    private final CoreScheduler scheduler;
    private final BlockSafety blockSafety;
    private final TeleportEntryHandler entryHandler;
    private final AsyncSafetyTeleporterAction action;
    private final Either<Location, DestinationInstance<?, ?>> locationOrDestination;
    private final boolean checkSafety;
    private final PassengerMode passengerMode;
    private final boolean checkPassengerEntry;
    private final Entity teleportee;
    private final CommandSender teleporter;
    private final CompletableFuture<Attempt<Void, TeleportFailureReason>> result = new CompletableFuture<>();

    private final List<Player> approvedPassengers = new ArrayList<>();
    private volatile World fromWorld;

    RegionizedTeleport(
            @NotNull CoreScheduler scheduler,
            @NotNull BlockSafety blockSafety,
            @NotNull TeleportEntryHandler entryHandler,
            @NotNull AsyncSafetyTeleporterAction action,
            @NotNull Either<Location, DestinationInstance<?, ?>> locationOrDestination,
            boolean checkSafety,
            @NotNull PassengerMode passengerMode,
            boolean checkPassengerEntry,
            @NotNull Entity teleportee,
            @NotNull CommandSender teleporter) {
        this.scheduler = scheduler;
        this.blockSafety = blockSafety;
        this.entryHandler = entryHandler;
        this.action = action;
        this.locationOrDestination = locationOrDestination;
        this.checkSafety = checkSafety;
        this.passengerMode = passengerMode;
        this.checkPassengerEntry = checkPassengerEntry;
        this.teleportee = teleportee;
        this.teleporter = teleporter;
    }

    CompletableFuture<Attempt<Void, TeleportFailureReason>> start() {
        onTeleporteeThread(() -> {
            fromWorld = teleportee.getWorld();
            Entity locationSource = getLocationSource();
            if (locationSource == teleportee) {
                resolveLocation();
                return;
            }
            // e.g. the respawn point of another player, which only the thread owning that player may read.
            scheduler.executeForEntity(locationSource, step(this::resolveLocation),
                    () -> fail(TeleportFailureReason.TELEPORT_FAILED, null));
        });
        return result;
    }

    private Entity getLocationSource() {
        DestinationInstance<?, ?> destination = locationOrDestination.getOrNull();
        return destination == null ? teleportee : destination.getLocationSource(teleportee);
    }

    private void resolveLocation() {
        Attempt<Location, TeleportFailureReason> location = action.getLocation(teleportee);
        if (location.isFailure()) {
            result.complete(Attempt.failure(location.getFailureReason(), location.getFailureMessage()));
            return;
        }
        DestinationInstance<?, ?> destination = locationOrDestination.getOrNull();
        if ((destination instanceof RespawnDestinationInstance || destination instanceof BedDestinationInstance)
                && getLocationSource() instanceof Player owner) {
            validateRespawnLocation(owner, location.get());
            return;
        }
        findSafeLocation(location.get());
    }

    /**
     * The respawn point was read without looking at the blocks around it, so find where to stand there now.
     */
    private void validateRespawnLocation(Player owner, Location respawnPoint) {
        respawnPoint.getWorld().getChunkAtAsync(respawnPoint).whenComplete((chunk, throwable) -> {
            if (throwable != null) {
                fail(TeleportFailureReason.TELEPORT_FAILED_EXCEPTION, throwable);
                return;
            }
            scheduler.executeAtLocation(respawnPoint, step(() -> {
                Location validated = PlayerCompatibility.validateRespawnLocation(owner, respawnPoint);
                if (validated == null) {
                    result.complete(Attempt.failure(TeleportFailureReason.NULL_LOCATION));
                    return;
                }
                Material block = validated.getBlock().getType();
                if (Tag.BEDS.isTagged(block) || block == Material.RESPAWN_ANCHOR) {
                    Location beside = blockSafety.findSafeSpawnLocation(validated);
                    if (beside != null) {
                        validated = beside;
                    }
                }
                findSafeLocation(validated);
            }));
        });
    }

    private void findSafeLocation(Location location) {
        if (!checkSafety) {
            checkEntry(location);
            return;
        }
        // Have the chunk loaded without blocking the thread ticking the teleportee's region.
        location.getWorld().getChunkAtAsync(location).whenComplete((chunk, throwable) -> {
            if (throwable != null) {
                fail(TeleportFailureReason.TELEPORT_FAILED_EXCEPTION, throwable);
                return;
            }
            scheduler.executeAtLocation(location, step(() -> {
                Location safeLocation = blockSafety.findSafeSpawnLocation(location);
                if (safeLocation == null) {
                    result.complete(Attempt.failure(TeleportFailureReason.UNSAFE_LOCATION));
                    return;
                }
                checkEntry(safeLocation);
            }));
        });
    }

    private void checkEntry(Location location) {
        if (!(teleportee instanceof Player player) || fromWorld.equals(location.getWorld())) {
            onTeleporteeThread(() -> teleport(location, null));
            return;
        }
        Runnable check = step(() -> {
            EntryDecision decision = entryHandler.checkEntry(teleporter, player, fromWorld, location.getWorld());
            if (!decision.allowed()) {
                // The teleporter has been told why already.
                result.complete(Attempt.failure(TeleportFailureReason.TELEPORT_FAILED));
                return;
            }
            onTeleporteeThread(() -> teleport(location, decision.fee()));
        });
        if (teleporter instanceof Player payer) {
            // Checking the entry fee reads the balance or inventory of the payer.
            scheduler.executeForEntity(payer, check, () -> fail(TeleportFailureReason.TELEPORT_FAILED, null));
        } else {
            check.run();
        }
    }

    private void teleport(Location location, @Nullable EntryFee fee) {
        Entity target = prepareVehicleAndPassengers(location);

        // Entry has been checked here, whatever else looks at this move does not need to check it again.
        boolean changesWorld = !fromWorld.equals(location.getWorld());
        if (changesWorld && teleportee instanceof Player player) {
            entryHandler.approveEntry(player, location.getWorld(), null);
        }
        CompletableFuture<Boolean> teleportFuture;
        try {
            // The server teleports whoever is riding the target along with it.
            teleportFuture = target.teleportAsync(location);
        } catch (Throwable throwable) {
            revokeApproval();
            throw throwable;
        }

        teleportFuture.whenComplete((success, throwable) -> {
            if (throwable != null) {
                revokeApproval();
                fail(TeleportFailureReason.TELEPORT_FAILED_EXCEPTION, throwable);
                return;
            }
            if (!Boolean.TRUE.equals(success)) {
                revokeApproval();
                Logging.warning("Failed to async teleport %s to %s. This is usually caused by another "
                        + "plugin canceling the teleport and not a bug with Multiverse.", teleportee.getName(), location);
                result.complete(Attempt.failure(TeleportFailureReason.TELEPORT_FAILED));
                return;
            }
            Logging.finer("Teleported async %s to %s", teleportee.getName(), location);
            if (fee != null) {
                entryHandler.collect(fee);
            }
            applyPostTeleportVelocity();
            result.complete(Attempt.success(null));
        });
    }

    /**
     * Applies the passenger mode. Unlike on other servers, a regionized server moves an entity together with
     * everything riding it, and refuses to teleport an entity that is riding something itself.
     *
     * @return The entity to teleport, which is the vehicle if it is meant to come along.
     */
    private Entity prepareVehicleAndPassengers(Location location) {
        Entity target = teleportee;
        if (teleportee.isInsideVehicle()) {
            if (passengerMode.isVehicleFollow()) {
                while (target.getVehicle() != null) {
                    target = target.getVehicle();
                }
            } else {
                teleportee.leaveVehicle();
            }
        }
        if (passengerMode.isDismountPassengers() && !passengerMode.isPassengersFollow()) {
            target.eject();
        }
        if (target instanceof Player vehiclePlayer && vehiclePlayer != teleportee
                && !fromWorld.equals(location.getWorld())) {
            EntryFee fee = null;
            if (checkPassengerEntry) {
                EntryDecision decision = entryHandler.checkEntry(
                        vehiclePlayer, vehiclePlayer, fromWorld, location.getWorld());
                if (!decision.allowed()) {
                    teleportee.leaveVehicle();
                    target = teleportee;
                }
                fee = decision.fee();
            }
            if (target == vehiclePlayer) {
                entryHandler.approveEntry(vehiclePlayer, location.getWorld(), fee);
                approvedPassengers.add(vehiclePlayer);
            }
        }
        leaveBehindPassengersDeniedEntry(target, location);
        return target;
    }

    private void leaveBehindPassengersDeniedEntry(Entity target, Location location) {
        if (fromWorld.equals(location.getWorld())) {
            return;
        }
        // Passengers are in the same region as their vehicle, so they are owned by this thread as well.
        for (Entity passenger : List.copyOf(target.getPassengers())) {
            if (passenger instanceof Player player && player != teleportee) {
                EntryFee fee = null;
                if (checkPassengerEntry) {
                    EntryDecision decision = entryHandler.checkEntry(player, player, fromWorld, location.getWorld());
                    if (!decision.allowed()) {
                        target.removePassenger(passenger);
                        continue;
                    }
                    fee = decision.fee();
                }
                entryHandler.approveEntry(player, location.getWorld(), fee);
                approvedPassengers.add(player);
            }
            leaveBehindPassengersDeniedEntry(passenger, location);
        }
    }

    private void applyPostTeleportVelocity() {
        locationOrDestination.peek(destination -> scheduler.runForEntityLater(teleportee, () -> {
            Vector velocity = destination.getVelocity(teleportee).getOrNull();
            if (velocity != null) {
                teleportee.setVelocity(velocity);
            }
        }, null, 1L));
    }

    private void revokeApproval() {
        if (teleportee instanceof Player player) {
            entryHandler.revokeApproval(player);
        }
        approvedPassengers.forEach(entryHandler::revokeApproval);
    }

    private void onTeleporteeThread(Runnable task) {
        scheduler.executeForEntity(teleportee, step(task), () -> fail(TeleportFailureReason.TELEPORT_FAILED, null));
    }

    /**
     * Makes sure that a step that throws still completes the teleport, as nothing else would.
     */
    private Runnable step(Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (Throwable throwable) {
                fail(TeleportFailureReason.TELEPORT_FAILED_EXCEPTION, throwable);
            }
        };
    }

    private void fail(TeleportFailureReason reason, @Nullable Throwable throwable) {
        if (throwable != null) {
            Logging.warning("Failed to teleport %s: %s", teleportee.getName(), throwable);
        }
        result.complete(Attempt.failure(reason));
    }
}
