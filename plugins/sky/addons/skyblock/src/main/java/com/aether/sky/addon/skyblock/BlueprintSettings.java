package com.aether.sky.addon.skyblock;

import com.aether.core.config.YamlCodec;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.YamlItemParser;
import com.aether.sky.api.GameModeProfile.Placement;
import com.aether.sky.api.GameModeProfile.Spawn;

import java.util.List;

final class BlueprintSettings {
    private static final Spawn DEFAULT_SPAWN = new Spawn(0, 3, 0, 0, 0);
    private static final ItemSpec DEFAULT_WAND = ItemSpec.fromToken("BLAZE_ROD");
    static final Placement DEFAULT = new Placement(DEFAULT_SPAWN, false, false, List.of(), DEFAULT_WAND, true);

    private static final YamlCodec<Spawn> SPAWN = YamlCodec.record(
            YamlCodec.doubleRange(-4096, 4096).optional("offset-x", DEFAULT_SPAWN.x()),
            YamlCodec.doubleRange(-4096, 4096).optional("offset-y", DEFAULT_SPAWN.y()),
            YamlCodec.doubleRange(-4096, 4096).optional("offset-z", DEFAULT_SPAWN.z()),
            YamlCodec.floatRange(-360, 360).optional("yaw", DEFAULT_SPAWN.yaw()),
            YamlCodec.floatRange(-90, 90).optional("pitch", DEFAULT_SPAWN.pitch()),
            Spawn::new);

    static final YamlCodec<Placement> CODEC = YamlCodec.record(
            SPAWN.optional("spawn", DEFAULT_SPAWN),
            YamlCodec.BOOL.optional("detect-bedrock-anchor", false),
            YamlCodec.BOOL.optional("clip-structures-to-island-bounds", false),
            YamlCodec.listOf(YamlCodec.NON_BLANK_STRING).optional("post-paste-commands", List.of()),
            YamlItemParser.codec().optional("wand", DEFAULT_WAND),
            YamlCodec.BOOL.optional("glass-walls", true),
            Placement::new);

    private BlueprintSettings() {}
}
