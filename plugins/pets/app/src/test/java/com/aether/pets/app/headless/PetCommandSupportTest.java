package com.aether.pets.app.headless;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.TextTags;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class PetCommandSupportTest {
    @Test
    void sendsOnlyTheChosenResultAndKeepsSilentCommandsQuiet(@TempDir Path dir) {
        try (var scope = new ResourceScope(error -> { throw new AssertionError(error); })) {
            var messages = new MessageBundle("pets", dir, path -> getClass().getResourceAsStream("/" + path), scope);
            var sent = new ArrayList<Component>();
            var feedback = new PetCommandSupport.Feedback(messages, sent::add);
            var tags = TextTags.of("action", "sit");
            feedback.result(true, "action.started", tags);
            feedback.result(false, "action.started", tags);
            var silent = new PetCommandSupport.Feedback(messages, null);
            silent.result(true, "action.started", tags);
            silent.result(false, "action.started", tags);
            assertEquals(List.of(messages.render("action.started", tags), messages.render("common.operation-failed")), sent);
        }
    }
}
