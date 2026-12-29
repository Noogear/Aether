package com.aether.engine.virtualblock;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import net.kyori.adventure.text.Component;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.component.CookingFuel;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.providers.number.floats.ResolvableFloat;
import net.minecraft.world.level.storage.loot.providers.number.ints.ResolvableInt;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Smelting simulation and Paper 26.3 recipe/fuel rules for {@link VirtualFurnace}. Advances
 * closed-window elapsed time via bounded event jumps without background tick schedulers.
 */
@TickThreadOnly
final class VirtualFurnaceEngine {

    /** Pure simulation hooks allowing headless unit tests without a running ServerLevel. */
    interface SmeltRules {
        @Nullable RecipeSpec findRecipe(ItemStack input);
        int burnDuration(ItemStack fuel);
        float speedMultiplier(ItemStack fuel);
        ItemStack fuelRemainder(ItemStack fuel);
    }

    /** Resolved recipe output, duration, and experience for a single smelting operation. */
    record RecipeSpec(ItemStack result, int cookingTime, float experience) {}

    private VirtualFurnaceEngine() {}

    static RecipeManager.CachedCheck<SingleRecipeInput, ? extends AbstractCookingRecipe> createRecipeCheck(
            VirtualFurnaceKind kind
    ) {
        return switch (kind) {
            case FURNACE -> RecipeManager.createCheck(RecipeType.SMELTING);
            case BLAST_FURNACE -> RecipeManager.createCheck(RecipeType.BLASTING);
            case SMOKER -> RecipeManager.createCheck(RecipeType.SMOKING);
        };
    }

    static BlockState defaultFurnaceBlockState(VirtualFurnaceKind kind) {
        return switch (kind) {
            case FURNACE -> Blocks.FURNACE.defaultBlockState();
            case BLAST_FURNACE -> Blocks.BLAST_FURNACE.defaultBlockState();
            case SMOKER -> Blocks.SMOKER.defaultBlockState();
        };
    }

    static BlockEntityType<? extends AbstractFurnaceBlockEntity> blockEntityType(VirtualFurnaceKind kind) {
        return switch (kind) {
            case FURNACE -> BlockEntityTypes.FURNACE;
            case BLAST_FURNACE -> BlockEntityTypes.BLAST_FURNACE;
            case SMOKER -> BlockEntityTypes.SMOKER;
        };
    }

    static RecipeType<? extends AbstractCookingRecipe> recipeType(VirtualFurnaceKind kind) {
        return switch (kind) {
            case FURNACE -> RecipeType.SMELTING;
            case BLAST_FURNACE -> RecipeType.BLASTING;
            case SMOKER -> RecipeType.SMOKING;
        };
    }

    static SmeltRules serverRules(
            ServerLevel level, BlockPos pos, BlockState furnaceState, Container container,
            RecipeManager.CachedCheck<SingleRecipeInput, ? extends AbstractCookingRecipe> check
    ) {
        return new ServerSmeltRules(level, pos, furnaceState, container, check);
    }

    static void openFurnaceMenu(
            VirtualFurnace furnace, ServerPlayer nmsPlayer, ServerLevel level, BlockPos pos,
            Component title, BooleanSupplier stageValid, Consumer<Boolean> onLitChanged, Runnable onClose
    ) {
        VirtualFurnaceContainer.openMenu(
                furnace, nmsPlayer, level, pos, title, stageValid, onLitChanged, onClose
        );
    }

    /**
     * Advances {@code furnace} by {@code elapsedTicks} using bounded event jumps (at most one
     * iteration per completed item or fuel unit). Must be called while holding {@code furnace.lock}.
     */
    static boolean advanceEventJump(VirtualFurnace furnace, long elapsedTicks, SmeltRules rules) {
        if (elapsedTicks <= 0L || furnace.frozen) return false;
        long remaining = elapsedTicks;
        boolean changed = false;
        ItemStack cachedInput = ItemStack.EMPTY;
        RecipeSpec cachedRecipe = null;

        while (remaining > 0L) {
            ItemStack input = furnace.slots.get(VirtualFurnace.SLOT_INPUT);
            RecipeSpec recipe = resolveCachedRecipe(input, cachedInput, cachedRecipe, rules);
            if (input != cachedInput) {
                cachedInput = input;
                cachedRecipe = recipe;
            }
            if (recipe == null || !canAcceptResult(furnace.slots.get(VirtualFurnace.SLOT_RESULT), recipe.result())) {
                changed |= coolDownIdle(furnace, remaining);
                break;
            }
            if (furnace.litTimeRemaining <= 0 && !igniteFuel(furnace, rules)) {
                changed |= coolDownUnlit(furnace, remaining);
                break;
            }
            changed |= stepBurning(furnace, recipe, remaining);
            if (furnace.lastStepTicks <= 0L) break;
            remaining -= furnace.lastStepTicks;
            if (furnace.slots.get(VirtualFurnace.SLOT_INPUT) != cachedInput) {
                cachedInput = ItemStack.EMPTY;
                cachedRecipe = null;
            }
        }
        return changed;
    }

    static boolean canAcceptResult(ItemStack existing, ItemStack produced) {
        if (produced.isEmpty()) return false;
        if (existing.isEmpty()) return true;
        if (!ItemStack.isSameItemSameComponents(existing, produced)) return false;
        int limit = Math.min(64, existing.getMaxStackSize());
        return existing.getCount() + produced.getCount() <= limit;
    }

    static void awardExperienceDirect(ServerPlayer player, int exp) {
        if (exp <= 0) return;
        ExperienceOrb.award(player.level(), player.position(), exp);
    }

    private static @Nullable RecipeSpec resolveCachedRecipe(
            ItemStack input, ItemStack cachedInput, @Nullable RecipeSpec cachedRecipe, SmeltRules rules
    ) {
        if (input.isEmpty()) return null;
        return input == cachedInput ? cachedRecipe : rules.findRecipe(input);
    }

    private static boolean coolDownIdle(VirtualFurnace furnace, long remaining) {
        boolean changed = false;
        long burnStep = Math.min(remaining, furnace.litTimeRemaining);
        if (burnStep > 0L) {
            furnace.litTimeRemaining = Math.max(0, furnace.litTimeRemaining - (int) burnStep);
            if (furnace.litTimeRemaining == 0) furnace.litTotalTime = 0;
            changed = true;
        }
        if (furnace.cookingTimer > 0) {
            furnace.cookingTimer = 0;
            changed = true;
        }
        return changed;
    }

    private static boolean coolDownUnlit(VirtualFurnace furnace, long remaining) {
        if (furnace.cookingTimer <= 0) return false;
        furnace.cookingTimer = (int) Math.max(0L, furnace.cookingTimer - remaining * 2L);
        return true;
    }

    private static boolean igniteFuel(VirtualFurnace furnace, SmeltRules rules) {
        ItemStack fuel = furnace.slots.get(VirtualFurnace.SLOT_FUEL);
        int duration = rules.burnDuration(fuel);
        if (duration <= 0) return false;
        float speed = rules.speedMultiplier(fuel);
        ItemStack remainder = rules.fuelRemainder(fuel);
        fuel.shrink(1);
        if (fuel.isEmpty()) {
            furnace.slots.set(VirtualFurnace.SLOT_FUEL, remainder);
        }
        furnace.litTimeRemaining = duration;
        furnace.litTotalTime = duration;
        furnace.speedMultiplier = speed > 0.0F ? speed : 1.0F;
        return true;
    }

    private static boolean stepBurning(VirtualFurnace furnace, RecipeSpec recipe, long remaining) {
        int cookTotal = Math.max(1, (int) Math.ceil(recipe.cookingTime() / Math.max(0.01F, furnace.speedMultiplier)));
        furnace.cookingTotalTime = cookTotal;
        int needed = Math.max(1, cookTotal - furnace.cookingTimer);
        long step = Math.min(remaining, Math.min(furnace.litTimeRemaining, needed));
        furnace.litTimeRemaining -= (int) step;
        if (furnace.litTimeRemaining == 0) furnace.litTotalTime = 0;
        furnace.cookingTimer += (int) step;
        furnace.lastStepTicks = step;
        if (furnace.cookingTimer >= cookTotal) completeCraft(furnace, recipe);
        return true;
    }

    private static void completeCraft(VirtualFurnace furnace, RecipeSpec recipe) {
        furnace.cookingTimer = 0;
        ItemStack input = furnace.slots.get(VirtualFurnace.SLOT_INPUT);
        input.shrink(1);
        if (input.isEmpty()) furnace.slots.set(VirtualFurnace.SLOT_INPUT, ItemStack.EMPTY);
        ItemStack output = furnace.slots.get(VirtualFurnace.SLOT_RESULT);
        ItemStack produced = recipe.result();
        if (output.isEmpty()) furnace.slots.set(VirtualFurnace.SLOT_RESULT, produced.copy());
        else output.grow(produced.getCount());
        furnace.storedExperience += Math.max(0.0F, recipe.experience());
    }

    private static final class ServerSmeltRules implements SmeltRules {
        private final ServerLevel level;
        private final BlockPos pos;
        private final BlockState furnaceState;
        private final Container container;
        private final RecipeManager.CachedCheck<SingleRecipeInput, ? extends AbstractCookingRecipe> check;
        private @Nullable LootContext cachedLootCtx;

        ServerSmeltRules(
                ServerLevel level, BlockPos pos, BlockState furnaceState, Container container,
                RecipeManager.CachedCheck<SingleRecipeInput, ? extends AbstractCookingRecipe> check
        ) {
            this.level = level;
            this.pos = pos;
            this.furnaceState = furnaceState;
            this.container = container;
            this.check = check;
        }

        @Override
        public @Nullable RecipeSpec findRecipe(ItemStack input) {
            SingleRecipeInput recipeInput = new SingleRecipeInput(input);
            Optional<? extends RecipeHolder<? extends AbstractCookingRecipe>> match =
                    check.getRecipeFor(recipeInput, level);
            if (match.isEmpty()) return null;
            AbstractCookingRecipe recipe = match.get().value();
            ItemStack out = recipe.assemble(recipeInput);
            return out.isEmpty() ? null : new RecipeSpec(out, recipe.cookingTime(), recipe.experience());
        }

        @Override
        public int burnDuration(ItemStack fuel) {
            if (fuel.isEmpty() || !fuel.has(DataComponents.COOKING_FUEL)) return 0;
            return ResolvableInt.getFromItem(
                    fuel, DataComponents.COOKING_FUEL, CookingFuel::burnTime, lootContext(), 0
            );
        }

        @Override
        public float speedMultiplier(ItemStack fuel) {
            if (fuel.isEmpty() || !fuel.has(DataComponents.COOKING_FUEL)) return 1.0F;
            return ResolvableFloat.getFromItem(
                    fuel, DataComponents.COOKING_FUEL, CookingFuel::speedMultiplier, lootContext(), 1.0F
            );
        }

        @Override
        public ItemStack fuelRemainder(ItemStack fuel) {
            ItemStackTemplate remainder = fuel.getItem().getCraftingRemainder();
            return remainder != null ? remainder.create() : ItemStack.EMPTY;
        }

        private LootContext lootContext() {
            if (cachedLootCtx == null) {
                LootParams params = new LootParams.Builder(level)
                        .withParameter(LootContextParams.BLOCK_STATE, furnaceState)
                        .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(pos))
                        .withParameter(LootContextParams.CONTAINER, container)
                        .create(LootContextParamSets.CONTAINER_PROCESS);
                cachedLootCtx = new LootContext.Builder(params).create(Optional.empty());
            }
            return cachedLootCtx;
        }
    }
}
