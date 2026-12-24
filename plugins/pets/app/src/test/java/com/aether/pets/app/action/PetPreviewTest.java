package com.aether.pets.app.action;

import org.junit.jupiter.api.Test;
import com.aether.engine.scene.SceneSpec;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PetPreviewTest {
    @Test
    void previewCapsEvenInfiniteActions() {
        assertFalse(PetPreviewController.limitReached(44));
        assertTrue(PetPreviewController.limitReached(45));
        assertTrue(PetPreviewController.limitReached(200));
    }

    @Test
    void preparedRotationMatchesTheCurveAndPreservesThePayload() {
        var motion = new ActionMotion(ActionMotion.Kind.DISPLAY_GYRO, new ActionMotion.Window(2, 82, 0, 0),
                new ActionMotion.Params(0.3, 6.28, 1, 0, 0, 0), ActionMotion.Extra.NONE);
        var label = new SceneSpec.TextNode(net.kyori.adventure.text.Component.text("pet"),
                SceneSpec.DisplayTransform.DEFAULT_CENTER, SceneSpec.TextStyle.DEFAULT);
        var frames = motion.displayFrames(label, new org.joml.Vector3f(2.0F, 2.0F, 2.0F));
        assertNotNull(frames);
        var out = new ActionMotion.MotionOutput();
        var scratch = new org.joml.Vector3f();
        assertEquals(20, frames.length);
        for (int tick = 0; tick <= 82; tick++) {
            out.reset();
            motion.evaluate(tick, 2f, true, scratch, out);
            int index = motion.frameIndex(tick);
            assertEquals(out.displayUpdated, index >= 0);
            if (!out.displayUpdated) continue;
            var node = (SceneSpec.TextNode) frames[index];
            assertTrue(node.text() == label.text());
            assertEquals(out.dispScale, node.transform().scale().x());
            assertEquals(out.dispRotY, node.transform().rotation().y());
            assertEquals(out.dispRotW, node.transform().rotation().w());
            assertEquals(4, node.transform().interpolationTicks());
        }
    }

    @Test
    void unboundedDisplayGyroSkipsPrebaking() {
        var motion = new ActionMotion(ActionMotion.Kind.DISPLAY_GYRO, new ActionMotion.Window(0, Integer.MAX_VALUE, 0, 0),
                new ActionMotion.Params(0.2, 6.28, 1, 0, 0, 0), ActionMotion.Extra.NONE);
        var label = new SceneSpec.TextNode(net.kyori.adventure.text.Component.text("pet"),
                SceneSpec.DisplayTransform.DEFAULT_CENTER, SceneSpec.TextStyle.DEFAULT);
        assertNull(motion.displayFrames(label, new org.joml.Vector3f(1.0F, 1.0F, 1.0F)));
    }
}
