package com.aether.gameplay.command;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.MessageComponentSerializer;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Brigadier command registration helpers built directly on Paper 26.3's native
 * {@link LifecycleEvents#COMMANDS} and {@link Commands} APIs.
 * <p>
 * Note: For standard Minecraft argument types (online players, items, block/fine positions, worlds,
 * UUIDs, durations, keys, registries), always prefer Paper 26.3's native
 * {@link io.papermc.paper.command.brigadier.argument.ArgumentTypes} directly over custom string parsing.
 */
public final class AetherBrigadier {

    private AetherBrigadier() {}

    public static void register(Plugin plugin, Consumer<Commands> registrar) {
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(registrar, "registrar");
        plugin.getLifecycleManager().registerEventHandler(
                LifecycleEvents.COMMANDS,
                event -> registrar.accept(event.registrar())
        );
    }

    public static Predicate<CommandSourceStack> requirePermission(String permission) {
        Objects.requireNonNull(permission, "permission");
        return stack -> stack.getSender().hasPermission(permission);
    }

    public static Predicate<CommandSourceStack> requirePlayerWithPermission(String permission) {
        Objects.requireNonNull(permission, "permission");
        return stack -> stack.getSender() instanceof Player && stack.getSender().hasPermission(permission);
    }

    /** Prefix-filtered case-insensitive suggestion provider without Stream or lower-case string allocation. */
    public static SuggestionProvider<CommandSourceStack> suggestStrings(Supplier<Iterable<String>> values) {
        Objects.requireNonNull(values, "values");
        return suggestStrings(ctx -> values.get());
    }

    /** Context-aware prefix-filtered suggestion provider (e.g. per-player unlocked catalog entries). */
    public static SuggestionProvider<CommandSourceStack> suggestStrings(
            Function<CommandContext<CommandSourceStack>, Iterable<String>> values
    ) {
        Objects.requireNonNull(values, "values");
        return (context, builder) -> {
            suggestFiltered(values.apply(context), builder);
            return builder.buildFuture();
        };
    }

    /** Async context-aware prefix-filtered suggestion provider (e.g. off-thread lookups without blocking tick threads). */
    public static SuggestionProvider<CommandSourceStack> suggestStringsAsync(
            Function<CommandContext<CommandSourceStack>, CompletableFuture<? extends Iterable<String>>> asyncValues
    ) {
        Objects.requireNonNull(asyncValues, "asyncValues");
        return (context, builder) -> asyncValues.apply(context).thenApply(candidates -> {
            suggestFiltered(candidates, builder);
            return builder.build();
        });
    }

    /**
     * Creates a native Paper 26.3 {@link CustomArgumentType.Converted} backed by a Brigadier word token,
     * providing client-side tab-completion and native Adventure {@link CommandSyntaxException} feedback.
     */
    public static <T> CustomArgumentType<T, String> wordArgument(
            Function<String, @Nullable T> parser,
            Function<String, Component> errorMessage,
            Supplier<Iterable<String>> suggestions
    ) {
        Objects.requireNonNull(suggestions, "suggestions");
        return wordArgument(parser, errorMessage, ctx -> suggestions.get());
    }

    /** Context-aware variant of {@link #wordArgument} tailoring tab-completions to the invoking sender. */
    public static <T> CustomArgumentType<T, String> wordArgument(
            Function<String, @Nullable T> parser,
            Function<String, Component> errorMessage,
            Function<CommandContext<CommandSourceStack>, Iterable<String>> contextualSuggestions
    ) {
        Objects.requireNonNull(parser, "parser");
        Objects.requireNonNull(errorMessage, "errorMessage");
        Objects.requireNonNull(contextualSuggestions, "contextualSuggestions");
        DynamicCommandExceptionType errorType = new DynamicCommandExceptionType(
                raw -> MessageComponentSerializer.message().serialize(errorMessage.apply(String.valueOf(raw)))
        );
        return new WordCustomArgument<>(parser, errorType, contextualSuggestions);
    }

    private record WordCustomArgument<T>(
            Function<String, @Nullable T> parser,
            DynamicCommandExceptionType errorType,
            Function<CommandContext<CommandSourceStack>, Iterable<String>> suggestions
    ) implements CustomArgumentType.Converted<T, String> {
        @Override
        public T convert(String nativeValue) throws CommandSyntaxException {
            T parsed = parser.apply(nativeValue);
            if (parsed == null) throw errorType.create(nativeValue);
            return parsed;
        }

        @Override
        public ArgumentType<String> getNativeType() {
            return StringArgumentType.word();
        }

        @Override
        @SuppressWarnings("unchecked")
        public <S> CompletableFuture<Suggestions> listSuggestions(CommandContext<S> ctx, SuggestionsBuilder builder) {
            if (ctx.getSource() instanceof CommandSourceStack) {
                suggestFiltered(suggestions.apply((CommandContext<CommandSourceStack>) ctx), builder);
            }
            return builder.buildFuture();
        }
    }

    /** Online player name suggestions respecting vanish visibility ({@link Player#canSee(Player)}). */
    public static SuggestionProvider<CommandSourceStack> suggestOnlinePlayers() {
        return (context, builder) -> {
            String remaining = builder.getRemaining();
            Player viewer = context.getSource().getSender() instanceof Player p ? p : null;
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (viewer != null && !viewer.canSee(player)) continue;
                String name = player.getName();
                if (startsWithIgnoreCase(name, remaining)) builder.suggest(name);
            }
            return builder.buildFuture();
        };
    }

    private static void suggestFiltered(@Nullable Iterable<String> values, SuggestionsBuilder builder) {
        if (values == null) return;
        String remaining = builder.getRemaining();
        for (String candidate : values) {
            if (candidate != null && startsWithIgnoreCase(candidate, remaining)) builder.suggest(candidate);
        }
    }

    private static boolean startsWithIgnoreCase(String candidate, String prefix) {
        return candidate.regionMatches(true, 0, prefix, 0, prefix.length());
    }
}
