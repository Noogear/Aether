package com.aether.pets.app.config;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import com.aether.pets.api.PetMode;
import org.bukkit.GameMode;
import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Core gameplay, command, menu, visibility, nickname, and integration settings for {@code AetherPets}.
 */
public record PetsCoreConfig(
        CommandsConfig commands,
        MenusConfig menus,
        SettingsConfig settings,
        VisibilityConfig visibility,
        NicknameConfig nickname,
        HooksConfig hooks
) {
    /** World and equipment filter mode. */
    public enum FilterMode { BLACK_LIST, WHITE_LIST }

    /** Primary command name, aliases, and help description. */
    public record CommandsConfig(String primary, List<String> aliases, String description) {
        public static final CommandsConfig DEFAULT = new CommandsConfig(
                "aetherpets", List.of("pet", "pets", "ap", "apets"), "AetherPets management command"
        );

        public CommandsConfig {
            aliases = List.copyOf(aliases);
        }
    }

    /** Optional built-in menu toggle enabling fully headless external-menu deployments. */
    public record MenusConfig(boolean enabled) {
        public static final MenusConfig DEFAULT = new MenusConfig(true);
    }

    /** Global default scale multiplier and extra vertical offset. */
    public record ScaleDefaults(double defaultScale, double defaultHeightOffset) {
        public static final ScaleDefaults DEFAULT = new ScaleDefaults(0.65D, 0.0D);
    }

    /** World blacklist/whitelist policy evaluated case-insensitively. */
    public record WorldFilterConfig(FilterMode mode, Set<String> blacklist, Set<String> whitelist) {
        public static final WorldFilterConfig DEFAULT = new WorldFilterConfig(FilterMode.BLACK_LIST, Set.of(), Set.of());

        public WorldFilterConfig {
            Objects.requireNonNull(mode, "mode");
            blacklist = normalizeLowerSet(blacklist);
            whitelist = normalizeLowerSet(whitelist);
        }

        /** Returns {@code true} if pets are permitted to spawn in {@code worldName}. */
        public boolean isWorldAllowed(String worldName) {
            String lower = worldName.toLowerCase(Locale.ROOT);
            return mode == FilterMode.BLACK_LIST ? !blacklist.contains(lower) : whitelist.contains(lower);
        }
    }

    /** Global default pet behavior and spawn policy. */
    public record SettingsConfig(
            String defaultPet,
            boolean defaultEnabled,
            boolean defaultNicknameVisible,
            PetMode defaultMode,
            boolean autoShowNametagOnRename,
            boolean despawnOnDeath,
            ScaleDefaults scale,
            WorldFilterConfig worldFilter
    ) {
        public static final SettingsConfig DEFAULT = new SettingsConfig(
                "allay", true, false, PetMode.COMFORT_HOVER, true, true, ScaleDefaults.DEFAULT, WorldFilterConfig.DEFAULT
        );
    }

    /** Automatic owner-state hiding rules. */
    public record VisibilityConfig(
            boolean hideWhenInvisible,
            boolean hideWhenVanished,
            boolean hideInCombat,
            int combatHideSeconds,
            Set<GameMode> hiddenGamemodes
    ) {
        public static final VisibilityConfig DEFAULT = new VisibilityConfig(
                true, true, false, 10, Set.of(GameMode.SPECTATOR)
        );

        public VisibilityConfig {
            hiddenGamemodes = copyGameModes(hiddenGamemodes);
        }
    }

    /** Validation rules applied to player-supplied pet nicknames. */
    public record NicknameConfig(
            int minLength,
            int maxLength,
            String allowedPattern,
            List<String> blockedWords,
            int cooldownSeconds,
            boolean allowMiniMessage,
            @Nullable Pattern pattern
    ) {
        public NicknameConfig(int min, int max, String allowed, List<String> blocked, int cooldown, boolean mini) {
            this(min, max, allowed, blocked, cooldown, mini, allowed.isBlank() ? null : Pattern.compile(allowed));
        }

        public static final NicknameConfig DEFAULT = new NicknameConfig(1, 32, "", List.of(), 0, false);

        public NicknameConfig {
            blockedWords = List.copyOf(blockedWords);
        }
    }

    /** External plugin integration toggles. */
    public record HooksConfig(boolean placeholderApiEnabled, boolean parseExternalPlaceholders) {
        public static final HooksConfig DEFAULT = new HooksConfig(true, true);
    }

    private static final YamlCodec<CommandsConfig> COMMANDS_CODEC = YamlCodec.record(
            YamlCodec.NON_BLANK_STRING.optional("primary", "aetherpets"),
            YamlCodec.STRING_LIST.optional("aliases", List.of("pet", "pets", "ap", "apets")),
            YamlCodec.STRING.optional("description", "AetherPets management command"),
            CommandsConfig::new
    );

    private static final YamlCodec<MenusConfig> MENUS_CODEC = YamlCodec.mapping(
            "Expected YAML mapping for menus", r -> {
                boolean enabled = r.opt("enabled", YamlCodec.BOOL, true);
                r.warnUnknownKeys();
                return new MenusConfig(enabled);
            }
    );

    private static final YamlCodec<PetMode> PET_MODE_CODEC = (node, diag) -> decodePetMode(node, diag);

    private static final YamlCodec<Set<String>> LOWER_STRING_SET_CODEC = YamlCodec.STRING_LIST.map(
            list -> list.isEmpty() ? Set.of() : Set.copyOf(list)
    );

    private static final YamlCodec<Set<GameMode>> GAMEMODE_SET_CODEC = YamlCodec.listOf(YamlCodec.enumOf(GameMode.class))
            .map(list -> list.isEmpty() ? Set.of() : Collections.unmodifiableSet(EnumSet.copyOf(list)));

    private static final YamlCodec<SettingsConfig> SETTINGS_CODEC = YamlCodec.mapping(
            "Expected YAML mapping for settings", r -> {
                String defaultPet = r.opt("default-pet", YamlCodec.NON_BLANK_STRING, "allay");
                boolean enabled = r.opt("default-enabled", YamlCodec.BOOL, true);
                boolean nickVis = r.opt("default-nickname-visible", YamlCodec.BOOL, false);
                PetMode mode = r.opt("default-mode", PET_MODE_CODEC, PetMode.COMFORT_HOVER);
                boolean autoTag = r.opt("auto-show-nametag-on-rename", YamlCodec.BOOL, true);
                boolean despawnDeath = r.opt("despawn-on-death", YamlCodec.BOOL, true);
                ScaleDefaults scale = new ScaleDefaults(
                        r.opt("default-scale", YamlCodec.doubleRange(0.05D, 16.0D), 0.65D),
                        r.opt("default-height-offset", YamlCodec.doubleRange(-8.0D, 8.0D), 0.0D)
                );
                WorldFilterConfig filter = new WorldFilterConfig(
                        r.opt("world-filter-mode", YamlCodec.enumOf(FilterMode.class), FilterMode.BLACK_LIST),
                        r.opt("world-blacklist", LOWER_STRING_SET_CODEC, Set.of()),
                        r.opt("world-whitelist", LOWER_STRING_SET_CODEC, Set.of())
                );
                r.warnUnknownKeys();
                return new SettingsConfig(defaultPet, enabled, nickVis, mode, autoTag, despawnDeath, scale, filter);
            }
    );

    private static final YamlCodec<VisibilityConfig> VISIBILITY_CODEC = YamlCodec.record(
            YamlCodec.BOOL.optional("hide-when-invisible", true),
            YamlCodec.BOOL.optional("hide-when-vanished", true),
            YamlCodec.BOOL.optional("hide-in-combat", false),
            YamlCodec.intRange(0, 3_600).optional("combat-hide-seconds", 10),
            GAMEMODE_SET_CODEC.optional("hidden-gamemodes", Set.of(GameMode.SPECTATOR)),
            VisibilityConfig::new
    );

    private static final YamlCodec<NicknameConfig> NICKNAME_CODEC = YamlCodec.mapping(
            "Expected YAML mapping for nickname", r -> {
                int min = r.opt("min-length", YamlCodec.intRange(0, 128), 1);
                int max = r.opt("max-length", YamlCodec.intRange(1, 256), 32);
                String pattern = r.opt("allowed-pattern", YamlCodec.STRING, "");
                List<String> blocked = r.opt("blocked-words", YamlCodec.STRING_LIST, List.of());
                int cooldown = r.opt("cooldown-seconds", YamlCodec.intRange(0, 86_400), 0);
                boolean mini = r.opt("allow-mini-message", YamlCodec.BOOL, false);
                r.warnUnknownKeys();
                try {
                    return validateNickname(r, new NicknameConfig(min, max, pattern, blocked, cooldown, mini));
                } catch (PatternSyntaxException ex) {
                    r.diagnostics().error(r.mapping().span(), r.mapping().fullPath("allowed-pattern"), ex.getMessage());
                    return null;
                }
            }
    );

    private static final YamlCodec<HooksConfig> HOOKS_CODEC = YamlCodec.record(
            YamlCodec.BOOL.optional("placeholder-api-enabled", true),
            YamlCodec.BOOL.optional("parse-external-placeholders", true),
            HooksConfig::new
    );

    static PetsCoreConfig decodeSections(YamlFieldReader root) {
        return new PetsCoreConfig(
                root.opt("commands", COMMANDS_CODEC, CommandsConfig.DEFAULT),
                root.opt("menus", MENUS_CODEC, MenusConfig.DEFAULT),
                root.opt("settings", SETTINGS_CODEC, SettingsConfig.DEFAULT),
                root.opt("visibility", VISIBILITY_CODEC, VisibilityConfig.DEFAULT),
                root.opt("nickname", NICKNAME_CODEC, NicknameConfig.DEFAULT),
                root.opt("hooks", HOOKS_CODEC, HooksConfig.DEFAULT)
        );
    }

    public static @Nullable PetMode decodePetMode(YamlNode node, ConfigDiagnostics diag) {
        if (!(node instanceof YamlNode.Scalar scalar)) {
            diag.error(node.span(), node.path(), "Expected pet mode string");
            return null;
        }
        PetMode parsed = PetMode.parse(scalar.asString());
        if (parsed == null) {
            diag.error(node.span(), node.path(),
                    "Unknown pet mode '" + scalar.asString() + "'; expected hover, shoulder, head, perch_left, or perch_right");
            return null;
        }
        return parsed;
    }

    private static @Nullable NicknameConfig validateNickname(YamlFieldReader r, NicknameConfig cfg) {
        if (cfg.minLength() > cfg.maxLength()) {
            r.diagnostics().error(r.mapping().span(), r.mapping().fullPath("min-length"),
                    "min-length (" + cfg.minLength() + ") exceeds max-length (" + cfg.maxLength() + ")");
            return null;
        }
        return cfg;
    }

    private static Set<String> normalizeLowerSet(Iterable<String> values) {
        Set<String> out = new LinkedHashSet<>();
        for (String value : values) {
            if (!value.isBlank()) {
                out.add(value.toLowerCase(Locale.ROOT));
            }
        }
        return out.isEmpty() ? Set.of() : Collections.unmodifiableSet(out);
    }

    private static Set<GameMode> copyGameModes(Set<GameMode> modes) {
        Objects.requireNonNull(modes, "hiddenGamemodes");
        return modes.isEmpty() ? Set.of() : Collections.unmodifiableSet(EnumSet.copyOf(modes));
    }
}
