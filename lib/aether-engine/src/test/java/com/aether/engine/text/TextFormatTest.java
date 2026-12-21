package com.aether.engine.text;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class TextFormatTest {

    @Test
    void formatsCompactNumbersGroupedNumbersDurationsAndProgressBars() {
        assertEquals("999", TextFormat.formatCompact(999L, TextFormat.CompactStyle.WESTERN, 2));
        assertEquals("1.5K", TextFormat.formatCompact(1_500L, TextFormat.CompactStyle.WESTERN, 2));
        assertEquals("2.35M", TextFormat.formatCompact(2_345_678L, TextFormat.CompactStyle.WESTERN, 2));
        assertEquals("-1.2B", TextFormat.formatCompact(-1_200_000_000L, TextFormat.CompactStyle.WESTERN, 1));
        assertEquals("1.5万", TextFormat.formatCompact(15_000L, TextFormat.CompactStyle.CJK, 2));
        assertEquals("2.5亿", TextFormat.formatCompact(250_000_000L, TextFormat.CompactStyle.CJK, 2));

        assertEquals("1,234,567", TextFormat.formatGrouped(1_234_567L));
        assertEquals("-98,765", TextFormat.formatGrouped(-98_765L));
        assertEquals("12,345.68", TextFormat.formatGrouped(12_345.678D, 2));
        assertEquals("1,000", TextFormat.formatGrouped(999.999D, 2));

        assertEquals("500ms", TextFormat.formatDurationMillis(500L, TextFormat.DurationStyle.SHORT));
        assertEquals("1d 2h 3m 4s", TextFormat.formatDuration(
                Duration.ofDays(1).plusHours(2).plusMinutes(3).plusSeconds(4), TextFormat.DurationStyle.SHORT));
        assertEquals("01:02:03", TextFormat.formatDuration(
                Duration.ofHours(1).plusMinutes(2).plusSeconds(3), TextFormat.DurationStyle.COLON));
        assertEquals("03:04", TextFormat.formatDuration(
                Duration.ofMinutes(3).plusSeconds(4), TextFormat.DurationStyle.COLON));

        assertEquals(
                Duration.ofDays(1).plusHours(2).plusMinutes(3).plusSeconds(4).plusMillis(500),
                TextFormat.parseDuration("1d2h3m4s500ms")
        );
        assertEquals(Duration.ofSeconds(1), TextFormat.parseDuration("20t"));
        assertThrows(IllegalArgumentException.class, () -> TextFormat.parseDuration(""));
        assertThrows(IllegalArgumentException.class, () -> TextFormat.parseDuration("10x"));

        Component half = TextFormat.progressBar(0.5D, 10, '|', '-', NamedTextColor.GREEN, NamedTextColor.GRAY);
        assertEquals("|||||-----", PlainTextComponentSerializer.plainText().serialize(half));
        assertEquals(2, half.children().size());
        Component full = TextFormat.progressBar(2.0D, 4, '#', '.', NamedTextColor.GREEN, NamedTextColor.GRAY);
        assertEquals("####", PlainTextComponentSerializer.plainText().serialize(full));
        assertEquals(0, full.children().size());
    }
}
