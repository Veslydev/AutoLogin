package dev.vesly.autologin;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.zenith.command.api.CommandContext;
import com.zenith.command.api.CommandSources;
import com.zenith.command.impl.SendMessageCommand;

import static com.mojang.brigadier.arguments.StringArgumentType.greedyString;
import static com.zenith.Globals.CONFIG;

/** Uses the public Zenith command registration API and Brigadier's named-child merge. */
final class TerminalSayCommand extends SendMessageCommand {
    private final AuthEngine engine;
    private final AutoLoginModule module;

    TerminalSayCommand(AuthEngine engine, AutoLoginModule module) {
        this.engine = engine;
        this.module = module;
    }

    @Override public LiteralArgumentBuilder<CommandContext> register() {
        var original = super.register();
        var handler = original.getArguments().stream().filter(node -> node.getName().equals("message"))
            .findFirst().orElseThrow().getCommand();
        return command(original.getLiteral()).then(argument("message", greedyString()).executes(context -> {
            CommandContext input = context.getSource();
            if (input.getSource() != CommandSources.TERMINAL) return handler.run(context);
            String text = context.getArgument("message", String.class);
            int end = text.indexOf(' ');
            if (!text.startsWith("/") || !engine.recognizesTerminalCommand(text.substring(1, end < 0 ? text.length() : end))) {
                return handler.run(context);
            }
            input.setSensitiveInput(true);
            if (CONFIG.interactiveTerminal.alwaysOnCompletions) {
                input.getEmbed().title("AutoLogin: terminal auth refused").description("Turn off Zenith's always-on completions first.");
            } else if (CONFIG.debug.packetLog.enabled) {
                input.getEmbed().title("AutoLogin: terminal auth refused").description("Zenith packet logging is enabled.");
            } else {
                boolean queued;
                try {
                    queued = module.terminalCommand(text.substring(1));
                } catch (RuntimeException failure) {
                    queued = false;
                }
                input.getEmbed().title(queued ? "AutoLogin: terminal auth queued" : "AutoLogin: terminal auth refused");
                if (!queued) input.getEmbed().description("Check opt-in, exact destination, active GAME prompt and argument layout.");
            }
            return OK;
        }));
    }
}
