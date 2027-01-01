package com.aether.sky.addon.oneblock.runtime;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.execution.ActionArgParsers;
import com.aether.core.execution.ActionNode;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ActionRuntime;
import com.aether.core.execution.CompiledText;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.execution.ContextKey;
import com.aether.core.execution.ContextSchema;
import com.aether.core.execution.ExecutionContext;
import com.aether.core.math.SeedMath;
import com.aether.core.registry.AssetKey;
import com.aether.engine.fx.ParticleBurstSpec;
import com.aether.engine.fx.PotionSpec;
import com.aether.engine.fx.SoundSpec;
import com.aether.engine.fx.YamlFxCodec;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.text.CompiledPlaceholderTemplate;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.TextParams;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.rules.OneBlockServices;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.LootEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.PhaseConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.EventStageEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.LootKind;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.MobPackEntry;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.MobPool;
import com.aether.sky.addon.oneblock.stage.OneBlockStageModel.MobStageEntry;
import com.aether.sky.addon.oneblock.storage.OneBlockLiveProgress;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Host adapter bridging {@link ActionProgram}, {@link ConditionExpr}, and OneBlock encounter
 * payloads (mob packs, event drops, potion buffs, particles, sounds) with {@link AetherScheduler},
 * {@link ParticleFx}, and {@link PlaceholderService}.
 */
@ThreadSafe
public final class OneBlockActionHost {

    private static final Logger LOG = LoggerFactory.getLogger(OneBlockActionHost.class);

    private record ProgressMeta(UUID islandId, String phaseId, long unlockAt, long minedCount, int stage) {}

    private record ActorMeta(
            @Nullable Player player, UUID playerId, @Nullable String worldName, int x, int y, int z
    ) {}

    private static final ContextSchema SCHEMA;
    private static final ContextKey<ActorMeta> ACTOR_KEY;
    private static final ContextKey<ProgressMeta> PROGRESS_KEY;

    static {
        ContextSchema.Builder b = ContextSchema.builder();
        ACTOR_KEY = b.register("player", "oneblock:player", (actor, suffix, qualifier) -> switch (suffix) {
            case "name" -> actor.player != null ? actor.player.getName() : "";
            case "uuid" -> actor.playerId.toString();
            case "world" -> actor.worldName != null ? actor.worldName : "";
            default -> null;
        });
        b.alias("block", ACTOR_KEY, (actor, suffix, qualifier) -> switch (suffix) {
            case "x" -> String.valueOf(actor.x);
            case "y" -> String.valueOf(actor.y);
            case "z" -> String.valueOf(actor.z);
            case "world" -> actor.worldName != null ? actor.worldName : "";
            default -> null;
        });
        PROGRESS_KEY = b.register("oneblock", "oneblock:progress", (meta, suffix, qualifier) -> switch (suffix) {
            case "stage" -> String.valueOf(meta.stage);
            case "mined" -> String.valueOf(meta.minedCount);
            case "phase" -> meta.phaseId;
            case "island" -> meta.islandId.toString();
            default -> null;
        });
        b.alias("phase", PROGRESS_KEY, (meta, suffix, qualifier) -> switch (suffix) {
            case "id" -> meta.phaseId;
            case "unlock_at" -> String.valueOf(meta.unlockAt);
            default -> null;
        });
        SCHEMA = b.build();
    }

    private final @Nullable AetherScheduler scheduler;
    private final @Nullable PlaceholderService placeholders;
    private final @Nullable ParticleFx particleFx;
    private final @Nullable ItemRegistry itemRegistry;

    public OneBlockActionHost(
            @Nullable AetherScheduler scheduler,
            @Nullable PlaceholderService placeholders,
            @Nullable ParticleFx particleFx,
            @Nullable ItemRegistry itemRegistry
    ) {
        this.scheduler = scheduler;
        this.placeholders = placeholders;
        this.particleFx = particleFx;
        this.itemRegistry = itemRegistry;
    }

    /** Schedules {@code task} onto {@code player}'s owning entity thread (or runs {@code retired} if absent). */
    public void scheduleOnEntity(Player player, Runnable task, @Nullable Runnable retired) {
        if (scheduler == null) {
            if (retired != null) retired.run();
            return;
        }
        scheduler.runOnEntity(player, task, retired);
    }

    /** Creates an {@link ExecutionContext} for evaluating {@code when} conditions or running {@link ActionProgram}s. */
    public ExecutionContext createContext(
            @Nullable Player player, UUID playerId, UUID islandId, PhaseConfig phase,
            long minedCount, int stage, @Nullable World world, int x, int y, int z
    ) {
        ExecutionContext ctx = ExecutionContext.create(SCHEMA);
        ctx.set(ACTOR_KEY, new ActorMeta(player, playerId, world != null ? world.getName() : null, x, y, z));
        ctx.set(PROGRESS_KEY, new ProgressMeta(islandId, phase.id(), phase.unlockAt(), minedCount, stage));
        ctx.withFallbackParams(key -> switch (key) {
            case "stage" -> String.valueOf(stage);
            case "mined" -> String.valueOf(minedCount);
            case "phase" -> phase.id();
            case "player" -> player != null ? player.getName() : "";
            default -> null;
        });
        if (player != null) {
            ctx.withPermissions(player::hasPermission);
        }
        if (placeholders != null && player != null) {
            ctx.withPlaceholders(placeholderResolver(placeholders, player));
        }
        return ctx;
    }

    private static ExecutionContext.PlaceholderResolver placeholderResolver(PlaceholderService service, Player viewer) {
        return new ExecutionContext.PlaceholderResolver() {
            @Override
            public @Nullable String resolve(CompiledText.PlaceholderToken token) {
                var tpl = token.cachedAttachment(CompiledPlaceholderTemplate::compile);
                return tpl.tokenCount() > 0 ? tpl.token(0).evaluate(service, viewer, viewer) : null;
            }

            @Override
            public double resolveNumberOrNaN(CompiledText.PlaceholderToken token) {
                var tpl = token.cachedAttachment(CompiledPlaceholderTemplate::compile);
                return tpl.tokenCount() > 0 ? tpl.token(0).resolveNumberOrNaN(service, viewer, viewer) : Double.NaN;
            }
        };
    }

    public java.util.function.Predicate<@Nullable ConditionExpr> conditions(
            @Nullable Player player, UUID playerId, UUID islandId, PhaseConfig phase,
            long minedCount, int stage, @Nullable World world, int x, int y, int z
    ) {
        var ctx = createContext(player, playerId, islandId, phase, minedCount, stage, world, x, y, z);
        return c -> c == null || c.test(ctx);
    }

    public boolean testCondition(
            @Nullable ConditionExpr condition, @Nullable Player player, UUID playerId, UUID islandId,
            PhaseConfig phase, long minedCount, int stage, @Nullable World world, int x, int y, int z
    ) {
        if (condition == null) return true;
        return condition.test(createContext(player, playerId, islandId, phase, minedCount, stage, world, x, y, z));
    }

    public java.util.function.Predicate<ConditionExpr> conditionTester(
            Player player, UUID islandId, OneBlockProgress.StageView view, World world, int x, int y, int z
    ) {
        return conditions(player, player.getUniqueId(), islandId,
                view.phase(), view.minedCount(), view.stage(), world, x, y, z);
    }

    public void executeProgram(
            @Nullable ActionProgram program, Player player, UUID islandId, PhaseConfig phase,
            long minedCount, int stage, World world, int x, int y, int z
    ) {
        if (program == null || program.isEmpty()) return;
        ExecutionContext ctx = createContext(player, player.getUniqueId(), islandId, phase, minedCount, stage, world, x, y, z);
        program.execute(ctx, new RuntimeAdapter(player));
    }

    /** Internal OneBlock record {@code EventOutcome}. */
    public record EventOutcome(List<ItemStack> drops, int lootExp) {
        public static final EventOutcome EMPTY = new EventOutcome(List.of(), 0);
    }

    public void spawnMobEntry(
            MobStageEntry entry, World world, int x, int y, int z, UUID islandId, UUID playerId, int stage
    ) {
        long seed = OneBlockProgress.stageSeed(islandId, playerId, stage, 0x2545F4914F6CDD1DL);
        spawnMobGroup(entry.pack(), entry.randomPool(), world, x, y, z, playerId, seed);
        emitFx(world, x, y, z, entry.particle(), entry.sound(), seed);
    }

    public EventOutcome executeEventEntry(
            EventStageEntry entry, Player player, World world, int x, int y, int z,
            UUID islandId, PhaseConfig phase, long minedCount, int stage
    ) {
        long seed = OneBlockProgress.stageSeed(islandId, player.getUniqueId(), stage, 0x9E3779B97F4A7C15L);
        spawnMobGroup(entry.mobPack(), entry.mobPool(), world, x, y, z, player.getUniqueId(), seed);
        applyBuffs(player, entry.effects());
        emitFx(world, x, y, z, entry.particle(), entry.sound(), seed);
        return buildEventDrops(entry, player, world, x, y, z, islandId, phase, minedCount, stage, seed);
    }

    public List<ItemStack> buildExtraDrops(List<ItemSpec> drops, Player player) {
        if (drops.isEmpty()) return List.of();
        List<ItemStack> built = new ArrayList<>(drops.size());
        appendFixed(built, drops, player);
        return built;
    }

    public void miningEffects(com.aether.engine.virtualblock.VirtualBlockProvider.BreakContext ctx, OneBlockGame game,
                       OneBlockProgress.StageView before) {
        for (int i = 0; i < game.programs.size(); i++) {
            executeProgram(game.programs.get(i), ctx.player(), game.island, before.phase(), before.minedCount(),
                    before.stage(), ctx.world(), ctx.x(), ctx.y(), ctx.z());
        }
        game.programs.clear();
        if (game.on(OneBlockServices.Kind.DISPLAY) && (game.notice != null || game.noticeFx != null)) {
            long seed = OneBlockProgress.stageSeed(game.island, ctx.player().getUniqueId(), before.stage(), 0x517CC1B727220A95L);
            rewardFx(ctx.player(), ctx.world(), ctx.x(), ctx.y(), ctx.z(), game.rules, game.noticeFx, seed);
        }
    }

    public void flushPrograms(Player player, com.aether.sky.api.Island island, OneBlockLiveProgress live,
                       PhaseConfig phase, World world) {
        var programs = live.run.game.programs;
        if (programs.isEmpty()) return;
        var area = island.area();
        for (int i = 0; i < programs.size(); i++) {
            executeProgram(programs.get(i), player, island.id(), phase, live.minedCount(), live.stage(),
                    world, area.anchorX(), area.baseY(), area.anchorZ());
        }
        programs.clear();
    }

    private void rewardFx(
            Player player, World world, int x, int y, int z,
            OneBlockPack rules, YamlFxCodec.@Nullable Fx override, long seed
    ) {
        if (!rules.on(OneBlockServices.Kind.DISPLAY)) return;
        ParticleBurstSpec burst = override != null && override.particle() != null ? override.particle() : rules.burst;
        SoundSpec soundSpec = override != null && override.sound() != null ? override.sound() : rules.sound;
        if (soundSpec != null) player.playSound(soundSpec.resolve(seed));
        if (particleFx != null && burst != null) {
            particleFx.burstAsync(world.getUID(), x + .5, y + 1.1, z + .5, burst.resolvedSpec(), burst.style(),
                    viewer -> viewer == player);
        }
    }

    public void emitFx(
            World world, int x, int y, int z,
            @Nullable ParticleBurstSpec particle, @Nullable SoundSpec sound, long seed
    ) {
        double cx = x + 0.5D, cy = y + 1.05D, cz = z + 0.5D;
        if (particle != null && particleFx != null) {
            particleFx.burstAsync(world, cx, cy, cz, particle.resolvedSpec(), particle.style());
        }
        if (sound != null) {
            world.playSound(sound.resolve(seed), cx, cy, cz);
        }
    }

    public void appendFixed(List<ItemStack> out, List<ItemSpec> items, Player player) {
        for (ItemSpec fixed : items) {
            ItemStack item = fixed.build(itemRegistry, null, player, null);
            if (!item.isEmpty()) out.add(item);
        }
    }

    private EventOutcome buildEventDrops(
            EventStageEntry entry, Player player, World world, int x, int y, int z,
            UUID islandId, PhaseConfig phase, long minedCount, int stage, long seed
    ) {
        int rolls = entry.rolls().sample(seed);
        if (entry.fixedDrops().isEmpty() && (rolls <= 0 || entry.loot().isEmpty())) {
            return EventOutcome.EMPTY;
        }
        List<ItemStack> out = new ArrayList<>(entry.fixedDrops().size() + rolls);
        appendFixed(out, entry.fixedDrops(), player);
        int lootExp = 0;
        if (rolls > 0 && !entry.loot().isEmpty()) {
            boolean[] used = entry.uniqueLoot() ? new boolean[entry.loot().size()] : null;
            ExecutionContext condCtx = entry.hasConditionalLoot()
                    ? createContext(player, player.getUniqueId(), islandId, phase, minedCount, stage, world, x, y, z)
                    : null;
            for (int i = 0; i < rolls; i++) {
                seed = SeedMath.mix(seed);
                LootEntry picked = entry.pickLoot(seed, used, c -> condCtx == null || c.test(condCtx));
                if (picked == null) break;
                seed = SeedMath.mix(seed);
                lootExp += applyLootEntry(picked, seed, player, out);
            }
        }
        return new EventOutcome(out, lootExp);
    }

    private int applyLootEntry(LootEntry picked, long seed, Player player, List<ItemStack> out) {
        if (picked.kind() == LootKind.EXP && picked.exp() != null) {
            return picked.exp().sample(seed);
        }
        if (picked.kind() == LootKind.ITEM) {
            ItemSpec resolved = picked.resolveItem(seed);
            if (resolved != null) {
                ItemStack item = resolved.build(itemRegistry, null, player, null);
                if (!item.isEmpty()) out.add(item);
            }
        }
        return 0;
    }

    private static void spawnMobGroup(
            List<MobPackEntry> pack, MobPool pool, World world,
            int x, int y, int z, UUID playerId, long seed
    ) {
        Location loc = OneBlockEncounters.safe(world, x, y, z);
        if (loc == null) return;
        for (MobPackEntry entry : pack) {
            if (!entry.type().isSpawnable()) continue;
            seed = SeedMath.mix(seed);
            int count = entry.count().sample(seed);
            for (int i = 0; i < count; i++) {
                OneBlockEncounters.spawn(world, loc, entry.type(), playerId);
            }
        }
        if (pool.enabled()) {
            seed = SeedMath.mix(seed);
            EntityType picked = pool.pickDeterministic(seed);
            if (picked != null && picked.isSpawnable()) {
                OneBlockEncounters.spawn(world, loc, picked, playerId);
            }
        }
    }

    private static void applyBuffs(Player player, List<PotionSpec> buffs) {
        if (buffs.isEmpty() || Bukkit.getServer() == null) return;
        for (PotionSpec buff : buffs) {
            PotionEffect effect = buff.resolve();
            if (effect == null) {
                LOG.warn("Unknown potion effect key '{}' in OneBlock event", buff.effectKey().asString());
                continue;
            }
            player.addPotionEffect(effect);
        }
    }

    private final class RuntimeAdapter implements ActionRuntime {
        private final Player player;

        public RuntimeAdapter(Player player) {
            this.player = Objects.requireNonNull(player, "player");
        }

        @Override
        public void runPlayerCommand(ExecutionContext ctx, CompiledText command) {
            String resolved = ActionArgParsers.sanitizeCmd(ctx.eval(command));
            if (resolved.isEmpty() || scheduler == null) return;
            scheduler.runOnEntity(player, () -> {
                if (player.isOnline()) player.performCommand(resolved);
            }, null);
        }

        @Override
        public void runConsoleCommand(ExecutionContext ctx, CompiledText command) {
            String resolved = ActionArgParsers.sanitizeCmd(ctx.eval(command));
            if (resolved.isEmpty() || scheduler == null) return;
            scheduler.runGlobal(() -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), resolved));
        }

        @Override
        public void sendMessage(ExecutionContext ctx, CompiledText text) {
            player.sendMessage(renderText(text, ctx));
        }

        @Override
        public void sendActionBar(ExecutionContext ctx, CompiledText text) {
            player.sendActionBar(renderText(text, ctx));
        }

        @Override
        public void showTitle(ExecutionContext ctx, ActionNode.Title title) {
            Title.Times times = Title.Times.times(
                    Duration.ofMillis(title.fadeInTicks() * 50L),
                    Duration.ofMillis(title.stayTicks() * 50L),
                    Duration.ofMillis(title.fadeOutTicks() * 50L)
            );
            player.showTitle(Title.title(renderText(title.title(), ctx), renderText(title.subtitle(), ctx), times));
        }

        @Override
        public void playSound(ExecutionContext ctx, ActionNode.Sound sound) {
            AssetKey key = sound.staticKey();
            if (key == null) {
                key = ActionArgParsers.parseSoundKeyOrNull(ctx.eval(sound.keyExpr()));
                if (key == null) return;
            }
            float vol = sound.volumeExpr().isStatic() ? sound.staticVolume() : parseFloat(sound.volumeExpr(), ctx);
            float pitch = sound.pitchExpr().isStatic() ? sound.staticPitch() : parseFloat(sound.pitchExpr(), ctx);
            player.playSound(Sound.sound(Key.key(key.namespace(), key.path()), Sound.Source.PLAYER, vol, pitch));
        }

        @Override
        public void scheduleDelay(ExecutionContext ctx, long ticks, Runnable continuation) {
            if (scheduler == null) {
                continuation.run();
                return;
            }
            scheduler.runOnEntityDelayed(player, ticks, () -> {
                if (player.isOnline()) continuation.run();
            }, null);
        }

        private float parseFloat(CompiledText expr, ExecutionContext ctx) {
            Float parsed = ActionArgParsers.tryParseFloat(ctx.eval(expr));
            return parsed != null ? parsed : 1.0F;
        }

        private Component renderText(CompiledText text, ExecutionContext ctx) {
            TextParams params = ctx::resolveParam;
            return text.cachedAttachment(CompiledRichText::compile)
                    .render(placeholders, player, player, params);
        }
    }
}
