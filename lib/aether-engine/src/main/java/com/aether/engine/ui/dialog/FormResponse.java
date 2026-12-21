package com.aether.engine.ui.dialog;

import io.papermc.paper.dialog.DialogResponseView;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.OptionalLong;

/**
 * Strongly-typed, null-safe reader wrapping Paper 26.3's native {@link DialogResponseView}
 * for {@link FormDialog} submissions.
 */
public final class FormResponse {

    private final DialogResponseView view;

    public FormResponse(DialogResponseView view) {
        this.view = Objects.requireNonNull(view, "view");
    }

    public String text(String key, String fallback) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(fallback, "fallback");
        String raw = view.getText(key);
        return raw != null ? raw : fallback;
    }

    public String trimmedText(String key) {
        String raw = view.getText(Objects.requireNonNull(key, "key"));
        return raw == null ? "" : raw.trim();
    }

    public boolean bool(String key, boolean fallback) {
        Boolean val = view.getBoolean(Objects.requireNonNull(key, "key"));
        return val != null ? val : fallback;
    }

    public float number(String key, float fallback) {
        Float val = view.getFloat(Objects.requireNonNull(key, "key"));
        return val != null && Float.isFinite(val) ? val : fallback;
    }

    public int integer(String key, int fallback) {
        Float val = view.getFloat(Objects.requireNonNull(key, "key"));
        return val != null && Float.isFinite(val) ? Math.round(val) : fallback;
    }

    public @Nullable String option(String key) {
        return view.getText(Objects.requireNonNull(key, "key"));
    }

    public <E extends Enum<E>> E enumOption(String key, Class<E> enumType, E fallback) {
        Objects.requireNonNull(enumType, "enumType");
        Objects.requireNonNull(fallback, "fallback");
        String raw = option(key);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Enum.valueOf(enumType, raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    public OptionalLong parseLong(String key) {
        String text = trimmedText(key);
        if (text.isEmpty()) return OptionalLong.empty();
        try {
            return OptionalLong.of(Long.parseLong(text));
        } catch (NumberFormatException ignored) {
            return OptionalLong.empty();
        }
    }

    public OptionalDouble parseDouble(String key) {
        String text = trimmedText(key);
        if (text.isEmpty()) return OptionalDouble.empty();
        try {
            double parsed = Double.parseDouble(text);
            return Double.isFinite(parsed) ? OptionalDouble.of(parsed) : OptionalDouble.empty();
        } catch (NumberFormatException ignored) {
            return OptionalDouble.empty();
        }
    }

    public DialogResponseView raw() { return view; }
}
