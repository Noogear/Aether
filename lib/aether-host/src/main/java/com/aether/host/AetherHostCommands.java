package com.aether.host;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContainer;
import com.aether.core.kernel.ReloadReport;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.registry.RegistrySnapshot;
import com.aether.gameplay.command.AetherBrigadier;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** Package-private Brigadier command tree for {@code /aether info|inspect|reload}. */
final class AetherHostCommands {

    private AetherHostCommands() {}

    static void register(AetherHostPlugin plugin, ShardedEventLoopGroup loops, Supplier<String> hookSummary) {
        AetherBrigadier.register(plugin, commands -> commands.register(
                Commands.literal("aether")
                        .requires(AetherBrigadier.requirePermission("aether.admin"))
                        .then(Commands.literal("info").executes(ctx -> sendInfo(plugin, loops, hookSummary, ctx.getSource())))
                        .then(Commands.literal("inspect")
                                .then(Commands.literal("registries").executes(ctx -> inspectRegistries(plugin, ctx.getSource()))))
                        .then(Commands.literal("reload")
                                .executes(ctx -> runReload(plugin, "host", ctx.getSource()))
                                .then(Commands.argument("target", StringArgumentType.word())
                                        .suggests((ctx, builder) -> {
                                            String prefix = builder.getRemainingLowerCase();
                                            if ("host".startsWith(prefix)) builder.suggest("host");
                                            if ("all".startsWith(prefix)) builder.suggest("all");
                                            for (ComponentContainer child : plugin.container().children()) {
                                                String name = child.ownerName();
                                                if (name.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                                                    builder.suggest(name);
                                                }
                                            }
                                            return builder.buildFuture();
                                        })
                                        .executes(ctx -> runReload(
                                                plugin, StringArgumentType.getString(ctx, "target"), ctx.getSource()
                                        ))))
                        .build(),
                "AetherLib V4 diagnostics, registry inspection, and reload"
        ));
    }

    private static int sendInfo(
            AetherHostPlugin plugin, ShardedEventLoopGroup loops, Supplier<String> hookSummary, CommandSourceStack source
    ) {
        String ver = escape(plugin.getPluginMeta().getVersion());
        source.sendRichReply(
                "<gold>[AetherLib " + ver + "]</gold> <gray>Shards:</gray> <white>" + loops.workerCount()
                        + "</white> <gray>| Registries:</gray> <white>" + plugin.registries().size()
                        + "</white> <gray>| Hooks:</gray> <white>" + escape(hookSummary.get()) + "</white>"
        );
        return 1;
    }

    private static int inspectRegistries(AetherHostPlugin plugin, CommandSourceStack source) {
        List<RegistrySnapshot> snapshots = plugin.registries().inspectAll();
        if (snapshots.isEmpty()) {
            source.sendRichReply("<gray>No registries registered.</gray>");
            return 1;
        }
        StringBuilder out = new StringBuilder();
        out.append("<gold>Registries (").append(snapshots.size()).append("):</gold>");
        for (RegistrySnapshot snap : snapshots) {
            out.append("\n<gray>- </gray><white>").append(escape(snap.id().asString()))
                    .append("</white> <gray>size=</gray>").append(snap.size())
                    .append(" <gray>holders=</gray>").append(snap.holderCount())
                    .append(" <gray>epoch=</gray>").append(snap.epoch());
            if (!snap.sampleKeys().isEmpty()) {
                out.append(" <dark_gray>[").append(escape(String.join(", ", snap.sampleKeys()))).append("]</dark_gray>");
            }
        }
        source.sendRichReply(out.toString());
        return 1;
    }

    private static int runReload(AetherHostPlugin plugin, String target, CommandSourceStack source) {
        String norm = target.strip().toLowerCase(Locale.ROOT);
        Executor ioExecutor = plugin.io(BackgroundIoExecutor.IoDomain.DISK);
        CompletableFuture<ReloadReport> future = switch (norm) {
            case "host" -> plugin.reloadComponentsAsync();
            case "all" -> plugin.reloadCascadeAsync();
            default -> plugin.container().reloadPluginAsync(target, ioExecutor);
        };
        future.whenCompleteAsync((report, error) -> reportOutcome(source, norm, report, error),
                plugin.scheduler().replies(source.getSender()));
        return 1;
    }

    private static void reportOutcome(
            CommandSourceStack source, String target, @Nullable ReloadReport report, @Nullable Throwable error
    ) {
        if (error != null) {
            source.sendRichFailure("<red>Reload error (" + escape(target) + "): " + escape(String.valueOf(error.getMessage())) + "</red>");
            return;
        }
        switch (Objects.requireNonNull(report, "report")) {
            case ReloadReport.Success ok -> source.sendRichSuccess(
                    "<green>AetherLib reloaded [" + escape(target) + "]: "
                            + ok.reloadedCount() + " component(s) in " + (ok.elapsedNanos() / 1_000_000L) + "ms.</green>"
            );
            case ReloadReport.Failure fail -> source.sendRichFailure(
                    "<red>Reload failed [" + escape(target) + "] at " + escape(fail.phase())
                            + ": " + escape(String.join("; ", fail.errors())) + "</red>"
            );
        }
    }

    private static String escape(String raw) {
        return MiniMessage.miniMessage().escapeTags(raw);
    }
}
