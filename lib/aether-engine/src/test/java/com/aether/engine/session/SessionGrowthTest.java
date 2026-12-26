package com.aether.engine.session;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class SessionGrowthTest {
    @Test
    void growthBetweenReadAndCompareAndSetKeepsUpdatedCell() {
        try (var sessions = SessionRegistry.forStandalone()) {
            SessionKey<Integer> key = sessions.keys().register("test:first", null, null, false);
            var session = sessions.attachSynthetic(UUID.randomUUID(), null);
            session.set(key, 10);
            var next = session.update(key, value -> {
                for (int i = 1; i <= 80; i++) {
                    SessionKey<Integer> extra = sessions.keys().register("test:key" + i, null, null, false);
                    session.set(extra, i);
                    assertEquals(i, session.get(extra));
                }
                return value + 1;
            });
            assertEquals(11, next);
            assertEquals(next, session.get(key));
        }
    }
}
