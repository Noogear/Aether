package com.aether.sky.addon.skyblock;

import com.aether.core.config.YamlCodec;
import com.aether.sky.api.GameModeProfile.Placement;
import com.aether.sky.api.GameModeProfile.Spawn;
import com.aether.sky.api.GameModeProfileCodecs;

final class BlueprintSettings {
    private static final Spawn DEFAULT_SPAWN = new Spawn(0, 3, 0, 0, 0);
    static final Placement DEFAULT = GameModeProfileCodecs.defaultPlacement(DEFAULT_SPAWN, false);
    static final YamlCodec<Placement> CODEC = GameModeProfileCodecs.placementCodec(DEFAULT_SPAWN, false);

    private BlueprintSettings() {}
}
