package com.aether.sky.app.player;

import com.aether.sky.app.i18n.SkyMessages;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;

/** Stores player preferences, long cooldowns and pending notices. */
public record SkyPlayerData(String name, Preferences prefs, Progress progress, String pending, boolean clear, String evict) {
    /** Per-player presentation and movement settings. */
    public record Preferences(String language, String mode, String border, boolean flight) {}
    /** Blueprint use counts and reset limits. */
    public record Progress(long createUntil, long resetUntil, int resets, String uses) {
        public int used(String key) {
            return counts().getInt(key);
        }

        public Progress record(String key, boolean reset, long until) {
            var counts = counts();
            counts.addTo(key, 1);
            StringBuilder encoded = new StringBuilder();
            counts.object2IntEntrySet().forEach(entry -> encoded.append(entry.getKey()).append('=').append(entry.getIntValue()).append(';'));
            return new Progress(reset ? createUntil : until, reset ? until : resetUntil, resets + (reset ? 1 : 0), encoded.toString());
        }

        private Object2IntOpenHashMap<String> counts() {
            var counts = new Object2IntOpenHashMap<String>();
            for (String part : uses.split(";")) {
                int equal = part.indexOf('=');
                if (equal > 0) counts.put(part.substring(0, equal), Integer.parseInt(part.substring(equal + 1)));
            }
            return counts;
        }
    }

    public SkyPlayerData preferences(Preferences value) { return new SkyPlayerData(name, value, progress, pending, clear, evict); }
    public SkyPlayerData progress(Progress value) { return new SkyPlayerData(name, prefs, value, pending, clear, evict); }

    public SkyPlayerData notify(SkyMessages labels, String message) {
        String next = pending.isEmpty() ? message : labels.text(prefs.language(), "alert", pending, message);
        if (next.length() > 2048) next = labels.text(prefs.language(), "abbreviated", next.substring(next.length() - 2040));
        return new SkyPlayerData(name, prefs, progress, next, clear, evict);
    }

    public SkyPlayerData removed(String island, boolean clearFlight) {
        return new SkyPlayerData(name, prefs, progress, pending, clear || clearFlight, island);
    }

    public SkyPlayerData entered(String current) {
        var next = clear ? new Preferences(prefs.language(), prefs.mode(), prefs.border(), false) : prefs;
        return new SkyPlayerData(current, next, progress, "", false, evict);
    }

    public SkyPlayerData arrived(String island) {
        if (!evict.equals(island)) return this;
        return new SkyPlayerData(name, prefs, progress, pending, clear, "");
    }
}
