package com.aether.engine.scene;

/**
 * Per-viewer visible scene cap for a named budget group registered on {@link SceneEngine}.
 *
 * @param maxVisiblePerViewer maximum simultaneously visible scenes in this group per viewer
 * @param exemptOwner         when {@code true}, scenes owned by the viewer bypass the group cap
 */
public record SceneBudgetPolicy(int maxVisiblePerViewer, boolean exemptOwner) {

    public SceneBudgetPolicy {
        if (maxVisiblePerViewer < 1) {
            throw new IllegalArgumentException("maxVisiblePerViewer must be >= 1: " + maxVisiblePerViewer);
        }
    }
}
