package com.aether.host;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContainer;
import com.aether.core.kernel.ReloadReport;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.registry.RegistrySnapshot;
import com.aether.engine.text.MessageBundle;
import com.aether.gameplay.command.AetherBrigadier;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/** Package-private Brigadier command tree for {@code /aether info|inspect|reload}. */
final class AetherHostCommands {

    private final AetherHostPlugin plugin;
    private final MessageBundle messages;

    AetherHostCommands(AetherHostPlugin plugin, MessageBundle messages) {
        this.plugin = plugin;
        this.messages = messages;
    }

    void register(ShardedEventLoopGroup loops, Supplier<String> hookSummary) {
        AetherBrigadier.register(plugin, commands -> commands.register(
                Commands.literal("aether")
                        .requires(AetherBrigadier.requirePermission("aether.admin"))
                        .then(Commands.literal("info").executes(ctx -> sendInfo(loops, hookSummary, ctx.getSource())))
                        .then(Commands.literal("inspect")
                                .then(Commands.literal("registries").executes(ctx -> inspectRegistries(ctx.getSource()))))
                        .then(Commands.literal("reload")
                                .executes(ctx -> runReload("host", ctx.getSource()))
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
                                                StringArgumentType.getString(ctx, "target"), ctx.getSource()
                                        ))))
                        .build(),
                "AetherLib diagnostics, registry inspection, and reload"
        ));
    }

    private int sendInfo(ShardedEventLoopGroup loops, Supplier<String> hookSummary, CommandSourceStack source) {
        source.sendReply(messages.render("info", plugin.getPluginMeta().getVersion(), loops.shardCount(),
                plugin.registries().size(), hookSummary.get()));
        return 1;
    }

    private int inspectRegistries(CommandSourceStack source) {
        List<RegistrySnapshot> snapshots = plugin.registries().inspectAll();
        if (snapshots.isEmpty()) {
            source.sendReply(messages.render("empty"));
            return 1;
        }
        var out = Component.text().append(messages.render("registries", snapshots.size()));
        for (RegistrySnapshot snap : snapshots) {
            String keys = snap.sampleKeys().isEmpty() ? "" : " [" + String.join(", ", snap.sampleKeys()) + "]";
            out.appendNewline().append(messages.render("entry", snap.id().asString(), snap.size(),
                    snap.holderCount(), snap.epoch(), keys));
        }
        source.sendReply(out.build());
        return 1;
    }

    private int runReload(String target, CommandSourceStack source) {
        String norm = target.strip().toLowerCase(Locale.ROOT);
        Executor ioExecutor = plugin.io(BackgroundIoExecutor.IoDomain.DISK);
        CompletableFuture<ReloadReport> future = switch (norm) {
            case "host" -> plugin.reloadComponentsAsync();
            case "all" -> plugin.reloadCascadeAsync();
            default -> plugin.container().reloadPluginAsync(target, ioExecutor);
        };
        future.whenCompleteAsync((report, error) -> reportOutcome(source, norm, report, error),
                plugin.scheduler().senderThread(source.getSender()));
        return 1;
    }

    private void reportOutcome(
            CommandSourceStack source, String target, @Nullable ReloadReport report, @Nullable Throwable error
    ) {
        if (error != null) {
            source.sendFailure(messages.render("error", target, String.valueOf(error.getMessage())));
            return;
        }
        switch (Objects.requireNonNull(report, "report")) {
            case ReloadReport.Success ok -> source.sendSuccess(messages.render("success",
                    target, ok.reloadedCount(), ok.elapsedNanos() / 1_000_000L));
            case ReloadReport.Failure fail -> source.sendFailure(messages.render("failed",
                    target, fail.phase(), String.join("; ", fail.errors())));
        }
    }
}
