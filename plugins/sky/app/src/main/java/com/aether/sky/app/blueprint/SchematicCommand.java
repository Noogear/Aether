package com.aether.sky.app.blueprint;

import java.util.List;
import com.aether.sky.api.SkyProblem;
import org.bukkit.block.structure.StructureRotation;

import java.util.Locale;

record SchematicCommand(Action action, String[] words) {
    enum Action {
        POS1(0, 0), POS2(0, 0), ORIGIN(0, 0), SHOW(0, 1), CLEARCACHE(0, 0), LIST(0, 0),
        SAVE(1, 2), PASTE(1, 5), DELETE(1, 1), RENAME(2, 2), EXPORT(1, 1), IMPORT(1, 1);

        private final int min;
        private final int max;

        Action(int min, int max) {
            this.min = min;
            this.max = max;
        }
    }

    private static final List<String> FILE_COMMANDS = List.of("schem list", "schem clearcache", "schem export",
            "schem import", "schem delete", "schem rename");
    private static final List<String> PLAYER_COMMANDS = java.util.stream.Stream.concat(FILE_COMMANDS.stream(),
            java.util.stream.Stream.of("schem pos1", "schem pos2", "schem origin", "schem show", "schem save", "schem paste")).toList();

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
