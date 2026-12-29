package org.mvplugins.multiverse.core.command;

import co.aikar.commands.BaseCommand;
import co.aikar.commands.BukkitCommandManager;
import co.aikar.commands.BukkitRootCommand;
import co.aikar.commands.CommandIssuer;
import org.jetbrains.annotations.Nullable;
import org.mvplugins.multiverse.core.utils.StringFormatter;
import org.mvplugins.multiverse.core.utils.scheduler.CoreScheduler;

import java.util.List;

public class MVRootCommand extends BukkitRootCommand {
    private final @Nullable CoreScheduler scheduler;

    protected MVRootCommand(BukkitCommandManager manager, String name) {
        this(manager, name, null);
    }

    MVRootCommand(BukkitCommandManager manager, String name, @Nullable CoreScheduler scheduler) {
        super(manager, name);
        this.scheduler = scheduler;
    }

    @Override
    public BaseCommand execute(CommandIssuer sender, String commandLabel, String[] args) {
        String[] quoteFormatedArgs = StringFormatter.parseQuotesInArgs(args).toArray(String[]::new);
        if (scheduler != null && scheduler.isRegionized() && !scheduler.isGlobalThread() && runsOnGlobalThread()) {
            // A regionized server runs the command of a player on the thread ticking that player. Worlds and the
            // configs are managed from the global thread though, like they are from the main thread elsewhere,
            // so that is where commands run. Whatever they do to a player or to blocks goes through the scheduler.
            scheduler.runGlobal(() -> super.execute(sender, commandLabel, quoteFormatedArgs));
            return null;
        }
        return super.execute(sender, commandLabel, quoteFormatedArgs);
    }

    private boolean runsOnGlobalThread() {
        // Other modules share this command manager and keep running where the server calls them.
        List<BaseCommand> children = getChildren();
        return !children.isEmpty() && children.stream()
                .allMatch(child -> child instanceof MultiverseCommand command && command.runsOnGlobalThread());
    }

    @Override
    public List<String> getTabCompletions(CommandIssuer sender, String alias, String[] args, boolean commandsOnly, boolean isAsync) {
        String[] quoteFormatedArgs = StringFormatter.parseQuotesInArgs(args).toArray(String[]::new);
        return super.getTabCompletions(sender, alias, quoteFormatedArgs, commandsOnly, isAsync)
                .stream()
                .map(StringFormatter::quoteMultiWordString)
                .toList();
    }
}
