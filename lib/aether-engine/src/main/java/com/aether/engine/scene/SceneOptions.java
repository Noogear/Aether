package com.aether.engine.scene;

import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Immutable spawning options controlling owner shard affinity, view radius, visibility filtering,
 * per-viewer budget group membership, and distance-tiered movement LOD for a virtual scene.
 */
public record SceneOptions(
        @Nullable UUID ownerId,
        double viewRadiusBlocks,
        @Nullable Predicate<Player> visibilityFilter,
        @Nullable String budgetGroup,
        SceneMoveLod moveLod
) {

    /** Default unowned scene options with 48-block view range, no budget group, and no movement LOD. */
    public static final SceneOptions DEFAULT = new SceneOptions(
            null, SceneEngine.DEFAULT_VIEW_RADIUS, null, null, SceneMoveLod.NONE
    );

    public SceneOptions {
        if (!Double.isFinite(viewRadiusBlocks) || viewRadiusBlocks < 4.0D) {
            throw new IllegalArgumentException("viewRadiusBlocks must be finite and >= 4.0: " + viewRadiusBlocks);
        }
        Objects.requireNonNull(moveLod, "moveLod");
        if (budgetGroup != null && budgetGroup.isBlank()) {
            throw new IllegalArgumentException("budgetGroup must not be blank");
        }
    }

    public SceneOptions withOwner(@Nullable UUID nextOwnerId) {
        return new SceneOptions(nextOwnerId, viewRadiusBlocks, visibilityFilter, budgetGroup, moveLod);
    }

    public SceneOptions withViewRadius(double nextViewRadiusBlocks) {
        return new SceneOptions(ownerId, nextViewRadiusBlocks, visibilityFilter, budgetGroup, moveLod);
    }

    public SceneOptions withVisibilityFilter(@Nullable Predicate<Player> nextFilter) {
        return new SceneOptions(ownerId, viewRadiusBlocks, nextFilter, budgetGroup, moveLod);
    }

    public SceneOptions withBudgetGroup(@Nullable String nextBudgetGroup) {
        return new SceneOptions(ownerId, viewRadiusBlocks, visibilityFilter, nextBudgetGroup, moveLod);
    }

    public SceneOptions withMoveLod(SceneMoveLod nextMoveLod) {
        return new SceneOptions(ownerId, viewRadiusBlocks, visibilityFilter, budgetGroup, nextMoveLod);
    }
}
