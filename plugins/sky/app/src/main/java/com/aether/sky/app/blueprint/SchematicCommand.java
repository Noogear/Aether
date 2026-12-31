package com.aether.sky.app.blueprint;

import com.aether.sky.api.SkyProblem;
import org.bukkit.block.structure.StructureRotation;

import java.util.List;
import java.util.Locale;

record SchematicCommand(Action action, String[] words) {
    enum Action {
        LIST(0, 0, false), CLEARCACHE(0, 0, false), EXPORT(1, 1, false), IMPORT(1, 1, false),
        DELETE(1, 1, false), RENAME(2, 2, false), POS1(0, 0, true), POS2(0, 0, true),
        ORIGIN(0, 0, true), SHOW(0, 1, true), SAVE(1, 2, true), PASTE(1, 5, true);

        private final int min;
        private final int max;
        final boolean playerOnly;
        private final String command = "schem " + name().toLowerCase(Locale.ROOT);

        Action(int min, int max, boolean playerOnly) {
            this.min = min;
            this.max = max;
            this.playerOnly = playerOnly;
        }
    }

    private static final List<String> FILE_COMMANDS = java.util.Arrays.stream(Action.values())
            .filter(a -> !a.playerOnly).map(a -> a.command).toList();
    private static final List<String> PLAYER_COMMANDS = java.util.Arrays.stream(Action.values()).map(a -> a.command).toList();

    static List<String> suggestions(boolean player) { return player ? PLAYER_COMMANDS : FILE_COMMANDS; }

    static SchematicCommand parse(String raw) {
        String[] words = raw.strip().split(" +");
        if (words.length < 2 || !words[0].equalsIgnoreCase("schem")) throw new SkyProblem("schem-usage");
        Action action;
        try {
            action = Action.valueOf(words[1].toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new SkyProblem("schem-usage");
        }
        if (words.length < action.min + 2 || words.length > action.max + 2) throw new SkyProblem("schem-usage");
        return new SchematicCommand(action, words);
    }

    String name() { return words[2]; }

    boolean flag(int index, boolean fallback) {
        if (index >= words.length) return fallback;
        return switch (words[index].toLowerCase(Locale.ROOT)) {
            case "true", "on" -> true;
            case "false", "off" -> false;
            default -> throw new SkyProblem("schem-usage");
        };
    }

    BlueprintPlacement.Options options() {
        StructureRotation rotation = switch (words.length > 3 ? words[3] : "0") {
            case "0" -> StructureRotation.NONE;
            case "90" -> StructureRotation.CLOCKWISE_90;
            case "180" -> StructureRotation.CLOCKWISE_180;
            case "270" -> StructureRotation.COUNTERCLOCKWISE_90;
            default -> throw new SkyProblem("schem-usage");
        };
        return new BlueprintPlacement.Options(rotation, flag(4, true), flag(5, true), flag(6, true));
    }
}
