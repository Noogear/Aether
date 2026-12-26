package com.aether.sky.app.player;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.kyori.adventure.text.Component;

import java.util.ArrayList;
import java.util.List;

/** Stores player preferences, long cooldowns and bounded pending notices. */
public record SkyPlayerData(String name, Preferences prefs, Progress progress, List<Component> pending, boolean clear, String evict) {
    private static final int MAX_PENDING_LINES = 20;
    public SkyPlayerData {
        pending = List.copyOf(pending);
    }

    /** Per-player presentation and movement settings. */
    public record Preferences(String mode, String border, boolean flight) {}

    /** Blueprint use counts and reset limits. */
    public record Progress(long createUntil, long resetUntil, int resets, String uses) {
        public int used(String key) {
            return counts().getInt(key);
        }

        public Progress record(String key, boolean reset, long until) {
            var counts = counts();
            counts.addTo(key, 1);
            StringBuilder encoded = new StringBuilder();
            counts.object2IntEntrySet().forEach(entry ->
                    encoded.append(entry.getKey()).append('=').append(entry.getIntValue()).append(';'));
            return new Progress(reset ? createUntil : until, reset ? until : resetUntil, resets + (reset ? 1 : 0), encoded.toString());
        }

        private Object2IntOpenHashMap<String> counts() {
            var counts = new Object2IntOpenHashMap<String>();
            if (uses.isEmpty()) return counts;
            for (String part : uses.split(";")) {
                int equal = part.indexOf('=');
                if (equal <= 0) {
                    throw new IllegalStateException("Corrupt uses_blob segment: " + part);
                }
                String raw = part.substring(equal + 1);
                if (!isNonNegativeInt(raw)) {
                    throw new IllegalStateException("Corrupt uses_blob count: " + part);
                }
                counts.put(part.substring(0, equal), Integer.parseInt(raw));
            }
            return counts;
        }

        private static boolean isNonNegativeInt(String raw) {
            if (raw.isEmpty() || raw.length() > 9) return false;
            for (int i = 0; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (c < '0' || c > '9') return false;
            }
            return true;
        }
    }

    public SkyPlayerData preferences(Preferences value) {
        return new SkyPlayerData(name, value, progress, pending, clear, evict);
    }

    public SkyPlayerData progress(Progress value) {
        return new SkyPlayerData(name, prefs, value, pending, clear, evict);
    }

    /** Appends a single offline notice, keeping at most the latest {@value #MAX_PENDING_LINES} entries. */
    public SkyPlayerData notify(Component message) {
        int start = Math.max(0, pending.size() + 1 - MAX_PENDING_LINES);
        var next = new ArrayList<>(pending.subList(start, pending.size()));
        next.add(message);
        return new SkyPlayerData(name, prefs, progress, next, clear, evict);
    }

    public SkyPlayerData removed(String island, boolean clearFlight) {
        return new SkyPlayerData(name, prefs, progress, pending, clear || clearFlight, island);
    }

    public SkyPlayerData entered(String current) {
        var next = clear ? new Preferences(prefs.mode(), prefs.border(), false) : prefs;
        return new SkyPlayerData(current, next, progress, List.of(), false, evict);
    }

    public SkyPlayerData arrived(String island) {
        if (!evict.equals(island)) return this;
        return new SkyPlayerData(name, prefs, progress, pending, clear, "");
    }
}
