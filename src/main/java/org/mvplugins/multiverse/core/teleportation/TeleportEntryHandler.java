package org.mvplugins.multiverse.core.teleportation;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import com.dumptruckman.minecraft.util.Logging;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jvnet.hk2.annotations.Service;

import org.mvplugins.multiverse.core.command.MVCommandManager;
import org.mvplugins.multiverse.core.economy.MVEconomist;
import org.mvplugins.multiverse.core.utils.result.ResultChain;
import org.mvplugins.multiverse.core.utils.scheduler.CoreScheduler;
import org.mvplugins.multiverse.core.world.LoadedMultiverseWorld;
import org.mvplugins.multiverse.core.world.MultiverseWorld;
import org.mvplugins.multiverse.core.world.WorldManager;
import org.mvplugins.multiverse.core.world.entrycheck.EntryFeeResult;
import org.mvplugins.multiverse.core.world.entrycheck.WorldEntryCheckerProvider;

/**
 * Decides whether a player may be teleported into another world, and collects the entry fee once they got there.
 * <br/>
 * Servers with a main thread run this from the teleport event. Regionized servers do not fire that event for plugin
 * teleports, so there the teleporter runs the same checks itself before it moves the player.
 */
@ApiStatus.Internal
@Service
public final class TeleportEntryHandler {

    private final Provider<WorldManager> worldManagerProvider;
    private final Provider<MVCommandManager> commandManagerProvider;
    private final WorldEntryCheckerProvider worldEntryCheckerProvider;
    private final MVEconomist economist;
    private final CoreScheduler scheduler;
    private final Map<UUID, Approval> approvals = new ConcurrentHashMap<>();

    @Inject
    TeleportEntryHandler(
            @NotNull Provider<WorldManager> worldManagerProvider,
            @NotNull Provider<MVCommandManager> commandManagerProvider,
            @NotNull WorldEntryCheckerProvider worldEntryCheckerProvider,
            @NotNull MVEconomist economist,
            @NotNull CoreScheduler scheduler) {
        this.worldManagerProvider = worldManagerProvider;
        this.commandManagerProvider = commandManagerProvider;
        this.worldEntryCheckerProvider = worldEntryCheckerProvider;
        this.economist = economist;
        this.scheduler = scheduler;
    }

    /**
     * Checks whether the teleporter may move the teleportee between the two worlds. When entry is denied the
     * teleporter is told why.
     * <br/>
     * Must run on the thread that owns the teleporter when it is a player, as their balance may be read.
     *
     * @param teleporter The sender responsible for the teleport, who also pays any entry fee.
     * @param teleportee The player being teleported.
     * @param from       The world the player is leaving.
     * @param to         The world the player is entering.
     * @return The decision for this teleport.
     */
    public @NotNull EntryDecision checkEntry(
            @NotNull CommandSender teleporter, @NotNull Player teleportee, @NotNull World from, @NotNull World to) {
        return checkEntry(teleporter, teleportee, from, to, false);
    }

    /**
     * Checks whether a player who has already been moved into another world may stay there.
     *
     * @param player The player that was moved.
     * @param from   The world the player came from.
     * @param to     The world the player is in now.
     * @return The decision for this move.
     */
    public @NotNull EntryDecision checkEntered(@NotNull Player player, @NotNull World from, @NotNull World to) {
        return checkEntry(player, player, from, to, true);
    }

    private @NotNull EntryDecision checkEntry(
            @NotNull CommandSender teleporter, @NotNull Player teleportee, @NotNull World from, @NotNull World to,
            boolean alreadyEntered) {
        WorldManager worldManager = worldManagerProvider.get();
        LoadedMultiverseWorld toWorld = worldManager.getLoadedWorld(to).getOrNull();
        if (toWorld == null) {
            Logging.fine("Player '%s' is teleporting to world '%s' which is not managed by Multiverse-Core. "
                    + "No further actions will be taken by Multiverse-Core.", teleportee.getName(), to.getName());
            return EntryDecision.ALLOWED;
        }
        if (from.equals(to)) {
            Logging.finer("Player '%s' is teleporting to the same world.", teleportee.getName());
            return EntryDecision.ALLOWED;
        }

        MultiverseWorld fromWorld = worldManager.getLoadedWorld(from).getOrNull();
        EntryFee[] fee = new EntryFee[1];
        boolean[] denied = new boolean[1];
        ResultChain entryResult = worldEntryCheckerProvider.forSender(teleporter).canEnterWorld(fromWorld, toWorld, alreadyEntered)
                .onSuccessReason(EntryFeeResult.Success.class, reason -> {
                    if (reason == EntryFeeResult.Success.ENOUGH_MONEY) {
                        fee[0] = new EntryFee((Player) teleporter, to, toWorld.getPrice(), toWorld.getCurrency());
                    }
                })
                .onFailure(results -> {
                    denied[0] = true;
                    commandManagerProvider.get().getCommandIssuer(teleporter)
                            .sendError(results.getLastResultMessage());
                });
        Logging.fine("Teleport result: %s", entryResult);
        return denied[0] ? EntryDecision.DENIED : new EntryDecision(true, fee[0]);
    }

    /**
     * Collects an entry fee from whoever was responsible for the teleport.
     *
     * @param fee The fee to collect.
     */
    public void collect(@NotNull EntryFee fee) {
        scheduler.executeForEntity(
                fee.payer(),
                () -> economist.payEntryFee(fee.payer(), fee.price(), fee.currency()),
                () -> Logging.fine("Entry fee for world '%s' was not collected as '%s' is no longer online.",
                        fee.destination().getName(), fee.payer().getName()));
    }

    /**
     * Remembers that this player passed {@link #checkEntry} for a world they are about to be moved to, so that
     * whatever notices the move afterwards knows not to check it a second time.
     * <br/>
     * Only used on servers with region threading, where the check cannot always happen in the same event that
     * moves the player. The approval is for a single move and does not last longer than a move takes.
     *
     * @param teleportee The player about to enter the world.
     * @param world      The world the player may enter.
     * @param fee        A fee to collect when the player has arrived, or null if there is none or if the caller
     *                   collects it.
     */
    public void approveEntry(@NotNull Player teleportee, @NotNull World world, @Nullable EntryFee fee) {
        approvals.put(teleportee.getUniqueId(), new Approval(world.getUID(), fee, System.nanoTime()));
    }

    /**
     * Whether this player currently has an approval to enter the world.
     *
     * @param teleportee The player entering the world.
     * @param world      The world being entered.
     * @return True if the entry has been checked already.
     */
    public boolean isEntryApproved(@NotNull Player teleportee, @NotNull World world) {
        Approval approval = approvals.get(teleportee.getUniqueId());
        return approval != null && approval.isFor(world);
    }

    /**
     * Uses up the approval of this player after they have entered a world, collecting the fee that came with it.
     *
     * @param teleportee The player that entered the world.
     * @param world      The world that was entered.
     * @return True if the entry had been checked already.
     */
    public boolean completeApprovedEntry(@NotNull Player teleportee, @NotNull World world) {
        Approval approval = approvals.remove(teleportee.getUniqueId());
        if (approval == null || !approval.isFor(world)) {
            return false;
        }
        if (approval.fee() != null) {
            collect(approval.fee());
        }
        return true;
    }

    /**
     * Forgets the approval of this player, for when they did not get moved after all.
     *
     * @param teleportee The player that was to enter a world.
     */
    public void revokeApproval(@NotNull Player teleportee) {
        approvals.remove(teleportee.getUniqueId());
    }

    private record Approval(@NotNull UUID worldUid, @Nullable EntryFee fee, long approvedAt) {
        private static final long VALID_NANOS = TimeUnit.SECONDS.toNanos(30);

        private boolean isFor(World world) {
            return worldUid.equals(world.getUID()) && System.nanoTime() - approvedAt < VALID_NANOS;
        }
    }

    /**
     * An entry fee that is owed once the player has made it into the world.
     *
     * @param payer       The player paying the fee.
     * @param destination The world the fee is for.
     * @param price       The amount to pay, negative to reward the player instead.
     * @param currency    The item to pay with, or null to use the economy plugin.
     */
    public record EntryFee(@NotNull Player payer, @NotNull World destination, double price, @Nullable Material currency) {
    }

    /**
     * The outcome of an entry check.
     *
     * @param allowed Whether the player may enter the world.
     * @param fee     The fee to collect after the player entered the world, if any.
     */
    public record EntryDecision(boolean allowed, @Nullable EntryFee fee) {
        static final EntryDecision ALLOWED = new EntryDecision(true, null);
        static final EntryDecision DENIED = new EntryDecision(false, null);
    }
}
