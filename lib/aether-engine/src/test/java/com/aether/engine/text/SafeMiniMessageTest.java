package com.aether.engine.text;

import com.aether.engine.text.SafeMiniMessage.ParseResult;
import com.aether.engine.text.SafeMiniMessage.RejectReason;
import com.aether.engine.text.SafeMiniMessage.SafeProfile;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.TextDecoration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link SafeMiniMessage} tiered tag whitelists, pure-plain fast path, injection defense,
 * control-character/legacy-code blocking, and {@link TextFormat#safeUserMiniMessage()}.
 */
final class SafeMiniMessageTest {

    @Test
    void safeUserProfileAllowsStylingAndBlocksDangerousTags() {
        assertSame(SafeMiniMessage.forProfile(SafeProfile.SAFE_USER), TextFormat.safeUserMiniMessage());

        // Allowed: gradient, bold, italic, color
        ParseResult ok = SafeMiniMessage.parseAndValidate(
                SafeProfile.SAFE_USER, "<gradient:#ff0000:#00ff00><bold>Kitsune</bold></gradient>", 1, 16, 128
        );
        ParseResult.Ok valid = assertInstanceOf(ParseResult.Ok.class, ok);
        assertEquals("Kitsune", valid.plainText());
        assertEquals(7, valid.visibleLength());
        assertTrue(valid.canonicalRaw().contains("bold") || valid.canonicalRaw().contains("<#"));

        // Blocked in SAFE_USER: click, hover, font, obfuscated, selector, nbt, newline
        Component injected = SafeMiniMessage.deserialize(
                SafeProfile.SAFE_USER,
                "<click:run_command:'/op me'><hover:show_text:'x'><obf><font:uniform><selector:@a>Hi</font></obf></hover></click>"
        );
        assertNull(injected.clickEvent());
        assertNull(injected.hoverEvent());
        assertNull(injected.font());
        assertFalse(injected.hasDecoration(TextDecoration.OBFUSCATED));
        // Disallowed tags remain literal escaped text (never interpreted as active events)
        assertTrue(SafeMiniMessage.plainText(injected).contains("<click:run_command:"));
    }

    @Test
    void chatInteractiveAllowsOnlySafeClickActionsAndBlocksCommandExecution() {
        Component safeSuggest = SafeMiniMessage.deserialize(
                SafeProfile.CHAT_INTERACTIVE, "<click:suggest_command:'/pet menu'><green>Click</green></click>"
        );
        assertNotNull(safeSuggest.clickEvent());
        assertEquals(ClickEvent.Action.SUGGEST_COMMAND, safeSuggest.clickEvent().action());

        Component unsafeRun = SafeMiniMessage.deserialize(
                SafeProfile.CHAT_INTERACTIVE, "<click:run_command:'/stop'>Boom</click>"
        );
        assertNull(unsafeRun.clickEvent());

        Component unsafeUrl = SafeMiniMessage.deserialize(
                SafeProfile.CHAT_INTERACTIVE, "<click:open_url:'https://evil.example'>Link</click>"
        );
        assertNull(unsafeUrl.clickEvent());
    }

    @Test
    void validationEnforcesPurePlainFastPathDualLengthLimitsAndControlCharGuards() {
        assertTrue(SafeMiniMessage.isPurePlain("Fluffy Pet 123"));
        assertFalse(SafeMiniMessage.isPurePlain("<red>Fluffy"));
        assertFalse(SafeMiniMessage.isPurePlain("Slash\\Name"));

        ParseResult.Ok plain = assertInstanceOf(ParseResult.Ok.class,
                SafeMiniMessage.parseAndValidate(SafeProfile.SAFE_USER, "  Buddy  ", 2, 16, 64));
        assertEquals("Buddy", plain.plainText());
        assertEquals("Buddy", plain.canonicalRaw());

        // Raw length exceeded
        ParseResult.Rejected rawLong = assertInstanceOf(ParseResult.Rejected.class,
                SafeMiniMessage.parseAndValidate(SafeProfile.SAFE_USER, "<red>abcdefghijk</red>", 1, 32, 10));
        assertEquals(RejectReason.RAW_TOO_LONG, rawLong.reason());

        // Visible too short (e.g. color tags only)
        ParseResult.Rejected visShort = assertInstanceOf(ParseResult.Rejected.class,
                SafeMiniMessage.parseAndValidate(SafeProfile.SAFE_USER, "<red><bold></bold></red>", 2, 16, 64));
        assertEquals(RejectReason.VISIBLE_TOO_SHORT, visShort.reason());
        assertEquals(0, visShort.measuredLength());

        // Visible too long
        ParseResult.Rejected visLong = assertInstanceOf(ParseResult.Rejected.class,
                SafeMiniMessage.parseAndValidate(SafeProfile.SAFE_USER, "<green>1234567890</green>", 1, 5, 64));
        assertEquals(RejectReason.VISIBLE_TOO_LONG, visLong.reason());
        assertEquals(10, visLong.measuredLength());

        // Control chars / newline / legacy section sign rejected by default
        ParseResult.Rejected newline = assertInstanceOf(ParseResult.Rejected.class,
                SafeMiniMessage.parseAndValidate(SafeProfile.SAFE_USER, "Line1\nLine2", 1, 32, 64));
        assertEquals(RejectReason.FORBIDDEN_CONTROL_CHAR, newline.reason());

        ParseResult.Rejected legacyCode = assertInstanceOf(ParseResult.Rejected.class,
                SafeMiniMessage.parseAndValidate(SafeProfile.SAFE_USER, "\u00A7cRed", 1, 32, 64));
        assertEquals(RejectReason.FORBIDDEN_CONTROL_CHAR, legacyCode.reason());

        // Multi-line opt-in allows '\n' while still blocking '\r' and '\0'
        assertInstanceOf(ParseResult.Ok.class,
                SafeMiniMessage.parseAndValidate(SafeProfile.SAFE_USER, "Line1\nLine2", 1, 32, 64, true));
        assertInstanceOf(ParseResult.Rejected.class,
                SafeMiniMessage.parseAndValidate(SafeProfile.SAFE_USER, "Line1\0Line2", 1, 32, 64, true));
    }
}
