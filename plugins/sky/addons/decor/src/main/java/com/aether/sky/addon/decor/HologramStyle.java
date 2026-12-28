package com.aether.sky.addon.decor;

import com.aether.core.config.YamlCodec;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.SafeMiniMessage;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Display;
import org.bukkit.entity.TextDisplay;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;

/** Compiles display metadata once per config revision and labels once per live scene. */
record HologramStyle(SceneSpec.DisplayTransform transform, SceneSpec.TextStyle text,
                     String separator, int refreshTicks, Set<String> allowed) {
    private static final List<String> PUBLIC = List.of("player_name", "aethersky_island_name",
            "aethersky_island_owner", "aethersky_island_members", "aethersky_island_online_members",
            "aethersky_island_visitors_count", "aethersky_island_size", "aethersky_growth_level");
    static final HologramStyle DEFAULT = new HologramStyle(SceneSpec.DisplayTransform.DEFAULT_CENTER,
            SceneSpec.TextStyle.DEFAULT, "\\n", 40, Set.copyOf(PUBLIC));
    private static final YamlCodec<String> ARGB = YamlCodec.STRING.validate(
            value -> value.matches("#[0-9a-fA-F]{8}"), "Expected #AARRGGBB");
    static final YamlCodec<HologramStyle> CODEC = YamlCodec.mapping("Expected hologram settings", r -> {
        var base = SceneSpec.DisplayTransform.DEFAULT_CENTER;
        var billboard = r.opt("billboard", YamlCodec.enumOf(Display.Billboard.class), Display.Billboard.CENTER);
        var scale = new Vector3f(r.opt("scale", YamlCodec.doubleRange(0.05, 8.0), 1.0).floatValue());
        int ticks = r.opt("interpolation-duration", YamlCodec.intRange(0, 59), 2);
        var transform = new SceneSpec.DisplayTransform(base.localOffset(), base.translation(), scale, base.rotation(),
                billboard, base.viewRange(), ticks, ticks);
        int argb = Integer.parseUnsignedInt(r.opt("background-color", ARGB, "#40000000").substring(1), 16);
        var style = new SceneSpec.TextStyle(argb, r.opt("line-width", YamlCodec.intRange(1, 4096), 200),
                r.opt("text-opacity", YamlCodec.intRange(0, 255), 255).byteValue(),
                r.opt("shadow", YamlCodec.BOOL, true), r.opt("see-through", YamlCodec.BOOL, false),
                false, TextDisplay.TextAlignment.CENTER);
        return new HologramStyle(transform, style, r.opt("line-separator", YamlCodec.NON_BLANK_STRING, DEFAULT.separator),
                r.opt("placeholder-refresh-ticks", YamlCodec.intRange(0, 72000), DEFAULT.refreshTicks),
                Set.copyOf(r.opt("allowed-placeholders", YamlCodec.STRING_LIST, PUBLIC)));
    });

    String lines(String raw) { return raw.replace(separator, "\n"); }

    SceneSpec.TextNode node(Component label) { return new SceneSpec.TextNode(label, transform, text); }

    // Management permission does not grant access to the island owner's private expansion fields.
    @Nullable CompiledRichText dynamic(String raw) {
        if (refreshTicks == 0 || !raw.contains("%")) return null;
        var profile = SafeMiniMessage.forProfile(SafeMiniMessage.SafeProfile.SAFE_USER);
        var template = CompiledRichText.compile(lines(raw), profile, null);
        if (!template.hasPlaceholders() || template.requiresViewer()) return null;
        for (int i = 0; i < template.placeholderCount(); i++) {
            var token = template.placeholder(i);
            if (!allowed.contains(token.namespace() + "_" + token.params())) return null;
        }
        return template;
    }
}
