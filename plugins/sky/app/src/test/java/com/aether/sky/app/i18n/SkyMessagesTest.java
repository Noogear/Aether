package com.aether.sky.app.i18n;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class SkyMessagesTest {
    @Test void substitutionIsLiteralAndSinglePass() {
        assertEquals("x $1{1} y", SkyMessages.format("x {0} {1}", "$1{1}", "y"));
    }
}
