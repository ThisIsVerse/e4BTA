package link.e4steam.e4bta;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.ArgumentBuilderLiteral;
import link.e4steam.E4steamClient;
import link.e4steam.steam.SteamSession;
import net.minecraft.core.net.command.CommandManager;
import net.minecraft.core.net.command.CommandSource;

public final class E4BtaCommand implements CommandManager.CommandRegistry {
    @Override
    public void register(CommandDispatcher<CommandSource> dispatcher) {
        dispatcher.register(ArgumentBuilderLiteral.<CommandSource>literal("e4bta")
                .requires(CommandSource::hasAdmin)
                .executes(context -> status(context.getSource()))
                .then(ArgumentBuilderLiteral.<CommandSource>literal("status")
                        .executes(context -> status(context.getSource())))
                .then(ArgumentBuilderLiteral.<CommandSource>literal("restart")
                        .executes(context -> restart(context.getSource()))));
    }

    private static int status(CommandSource source) {
        SteamSession session = E4steamClient.session;
        source.sendMessage(session == null ? "Steam tunnel: not running" : session.describe());
        return 1;
    }

    private static int restart(CommandSource source) {
        SteamSession session = E4steamClient.session;
        if (session == null || !session.restart()) {
            source.sendMessage("There is no Steam tunnel to restart");
            return 0;
        }
        source.sendMessage("Restarting the Steam tunnel, players connected through Steam will need to rejoin");
        return 1;
    }
}
