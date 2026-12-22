package com.aether.pets.app.appearance;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlInheritance;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.YamlItemParser;
import com.aether.engine.skin.SkinSource;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetMode;
import com.aether.pets.app.config.PetsConfig;
import com.aether.pets.app.config.PetsCoreConfig;
import org.bukkit.entity.Display;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Parses YAML pet template packs into immutable {@link CompiledPetTemplate} entries and {@link PetCatalog} snapshots.
 */
public final class PetTemplateLoader {

    /** Concrete scene rendering archetype selected for a pet template. */
    public enum AppearanceKind { MOB, PLAYER, ARMOR_STAND, ITEM_DISPLAY, BLOCK_DISPLAY }

    /** Display entity rendering flags and interpolation timing. */
    public record DisplayOptions(
            Display.Billboard billboard,
            ItemDisplay.ItemDisplayTransform itemTransform,
            int interpolationDuration,
            @Nullable String blockStateSpec,
            boolean visible,
            boolean glowing
    ) {}

    /** ArmorStand rig flags overriding global defaults. */
    public record ArmorStandOptions(boolean small, boolean arms, @Nullable Boolean marker) {}

    /** Parsed template combining public {@link PetDefinition} metadata with appearance assets. */
    public record CompiledPetTemplate(
            PetDefinition definition,
            AppearanceKind kind,
            @Nullable ItemSpec menuItem,
            @Nullable SkinSource menuSkullSource,
            @Nullable SkinSource skinSource,
            Map<EquipmentSlot, ItemSpec> templateEquipment,
            DisplayOptions displayOptions,
            ArmorStandOptions armorStandOptions
    ) {
        public CompiledPetTemplate {
            templateEquipment = templateEquipment.isEmpty() ? Map.of() : Collections.unmodifiableMap(new EnumMap<>(templateEquipment));
        }
    }

    /** Immutable snapshot of all loaded pet templates indexed by lowercase ID. */
    public record PetCatalog(Map<String, CompiledPetTemplate> byId, List<PetDefinition> definitions, long revision) {
        public @Nullable CompiledPetTemplate find(@Nullable String petId) {
            return petId == null ? null : byId.get(petId.toLowerCase(Locale.ROOT));
        }
    }

    private static final YamlItemParser.ParseOptions MENU_ITEM_OPTIONS =
            new YamlItemParser.ParseOptions(null, Set.of("skull-source"), false, false);
    private static final Map<String, EntityType> ENTITY_TYPES = buildEntityIndex();
    private static final YamlCodec<ItemDisplay.ItemDisplayTransform> ITEM_TRANSFORM_CODEC =
            YamlCodec.enumOf(ItemDisplay.ItemDisplayTransform.class);
    private static final Map<String, AppearanceKind> APPEARANCE_KINDS = Map.of(
            "mob", AppearanceKind.MOB,
            "player", AppearanceKind.PLAYER,
            "mannequin", AppearanceKind.PLAYER,
            "armor_stand", AppearanceKind.ARMOR_STAND,
            "armorstand", AppearanceKind.ARMOR_STAND,
            "item_display", AppearanceKind.ITEM_DISPLAY,
            "block_display", AppearanceKind.BLOCK_DISPLAY
    );
    private static final Display.Billboard[] BILLBOARDS = Display.Billboard.values();

    private PetTemplateLoader() {}

    /** Parses one YAML pet-pack file into a lowercase-keyed map of compiled templates with inheritance support. */
    public static Map<String, CompiledPetTemplate> parseFile(
            YamlSection root, PetsConfig config, ConfigDiagnostics diagnostics
    ) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(diagnostics, "diagnostics");
        return compilePack(Map.of(root.sourceName(), root), config, 0L, diagnostics).byId();
    }

    /**
     * Resolves cross-file template inheritance ({@code extends} and {@code abstract: true}) via
     * {@link YamlInheritance#resolvePack} and compiles every concrete pet template into a {@link PetCatalog}.
     */
    public static PetCatalog compilePack(
            Map<String, YamlSection> fileSections, PetsConfig config, long revision, ConfigDiagnostics diagnostics
    ) {
        Objects.requireNonNull(fileSections, "fileSections");
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(diagnostics, "diagnostics");
        Map<String, YamlSection> resolved = YamlInheritance.resolvePack(fileSections, "pets", true, diagnostics);
        Map<String, CompiledPetTemplate> compiled = new LinkedHashMap<>(resolved.size());
        List<PetDefinition> defs = new ArrayList<>(resolved.size());
        for (var entry : resolved.entrySet()) {
            YamlNode node = entry.getValue().asNode();
            if (!(node instanceof YamlNode.Mapping petNode)) {
                diagnostics.error(node.span(), node.path(), "Expected YAML mapping for pet '" + entry.getKey() + "'");
                continue;
            }
            CompiledPetTemplate template = parseTemplate(entry.getKey(), petNode, config, diagnostics);
            if (template != null) {
                compiled.put(entry.getKey(), template);
                defs.add(template.definition());
            }
        }
        return new PetCatalog(
                compiled.isEmpty() ? Map.of() : Collections.unmodifiableMap(compiled),
                defs.isEmpty() ? List.of() : List.copyOf(defs),
                revision
        );
    }

    /** Resolves an MC 26.3 Bukkit {@link EntityType} from a config name, ignoring case and {@code minecraft:}. */
    public static @Nullable EntityType resolveEntityType(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (norm.startsWith("minecraft:")) {
            norm = norm.substring("minecraft:".length());
        }
        return ENTITY_TYPES.get(norm.replace('-', '_'));
    }

    private static @Nullable CompiledPetTemplate parseTemplate(
            String id, YamlNode.Mapping node, PetsConfig config, ConfigDiagnostics diag
    ) {
        YamlFieldReader r = node.reader(diag);
        String displayName = r.opt("display-name", YamlCodec.STRING, id);
        String permission = r.opt("permission", YamlCodec.STRING, "aetherpets.pet." + id.toLowerCase(Locale.ROOT));
        YamlNode.Mapping appMap = r.optMapping("appearance");
        if (appMap == null) {
            diag.error(node.span(), node.fullPath("appearance"), "Missing required 'appearance' section");
            return null;
        }
        ParsedAppearance app = parseAppearance(id, appMap, config, diag);
        if (app == null) {
            return null;
        }
        YamlNode.Mapping menuMap = r.optMapping("menu-item");
        ItemSpec menuItem = menuMap != null ? YamlItemParser.parse(menuMap.section(), diag, MENU_ITEM_OPTIONS) : null;
        SkinSource menuSkull = menuMap != null ? parseMenuSkull(menuMap) : null;
        ParsedMovement move = parseMovementOverride(r.optMapping("movement"), config, diag);
        Float tagOffset = parseNametagOverride(r.optMapping("nametag"), diag);
        PetDefinition.BehaviorSpec behavior = parseBehavior(
                r.optMapping("interaction"), r.optMapping("actions"), config, diag
        );
        PetDefinition def = new PetDefinition(
                id, displayName, permission,
                new PetDefinition.AppearanceSpec(app.kind.name().toLowerCase(Locale.ROOT), app.entityType, app.baby, app.props),
                new PetDefinition.VisualSpec(app.scale, move.heightOffset, move.sx, move.sy, move.sz, tagOffset),
                behavior, move.override
        );
        r.warnUnknownKeys();
        return new CompiledPetTemplate(def, app.kind, menuItem, menuSkull, app.skin, app.equipment, app.display, app.stand);
    }

    private record ParsedAppearance(
            AppearanceKind kind, EntityType entityType, boolean baby, double scale,
            Map<String, Object> props, @Nullable SkinSource skin,
            Map<EquipmentSlot, ItemSpec> equipment, DisplayOptions display, ArmorStandOptions stand
    ) {}

    private static @Nullable ParsedAppearance parseAppearance(
            String id, YamlNode.Mapping appNode, PetsConfig config, ConfigDiagnostics diag
    ) {
        YamlFieldReader r = appNode.reader(diag);
        String entityRaw = r.req("entity", YamlCodec.NON_BLANK_STRING);
        EntityType entityType = resolveEntityType(entityRaw);
        if (entityType == null) {
            diag.error(appNode.span(), appNode.fullPath("entity"), "Unknown entity type '" + entityRaw + "' in pet '" + id + "'");
            return null;
        }
        String rawType = r.opt("type", YamlCodec.STRING, "auto").trim().toLowerCase(Locale.ROOT);
        AppearanceKind kind = resolveKind(rawType, entityType);
        boolean baby = r.opt("baby", YamlCodec.BOOL, false);
        double scale = r.opt("scale", YamlCodec.doubleRange(0.05D, 16.0D), config.core().settings().scale().defaultScale());
        boolean visible = r.opt("visible", YamlCodec.BOOL, true);
        boolean glowing = r.opt("glowing", YamlCodec.BOOL, false);
        ArmorStandOptions stand = new ArmorStandOptions(
                r.opt("small", YamlCodec.BOOL, true),
                r.opt("arms", YamlCodec.BOOL, true),
                r.optNullable("marker", YamlCodec.BOOL)
        );
        SkinSource skin = SkinSource.parse(r.opt("skin", YamlCodec.STRING, ""));
        Map<String, Object> props = readRawMap(r.optMapping("properties"));
        Map<EquipmentSlot, ItemSpec> equip = parseEquipment(r.optMapping("equipment"), diag);
        DisplayOptions display = parseDisplayOptions(r, props, config, visible, glowing);
        r.warnUnknownKeys();
        return new ParsedAppearance(kind, entityType, baby, scale, props, skin, equip, display, stand);
    }

    private static DisplayOptions parseDisplayOptions(
            YamlFieldReader r, Map<String, Object> props, PetsConfig config, boolean visible, boolean glowing
    ) {
        ItemDisplay.ItemDisplayTransform transform = r.opt(
                "item-display-transform", ITEM_TRANSFORM_CODEC, config.visual().visual().itemDisplayTransform()
        );
        int interp = r.opt("interpolation-duration", YamlCodec.intRange(0, 40), config.visual().visual().displayInterpolationDuration());
        Display.Billboard billboard = parseBillboard(props.get("billboard"));
        Object blockVal = props.get("block");
        String blockSpec = blockVal != null ? blockVal.toString() : null;
        return new DisplayOptions(billboard, transform, interp, blockSpec, visible, glowing);
    }

    private record ParsedMovement(
            PetDefinition.MovementOverride override, double heightOffset, double sx, double sy, double sz
    ) {}

    private static ParsedMovement parseMovementOverride(
            YamlNode.@Nullable Mapping node, PetsConfig config, ConfigDiagnostics diag
    ) {
        var defaults = config.runtime().movement();
        var shDefault = defaults.shoulderOffset();
        if (node == null) {
            return new ParsedMovement(PetDefinition.MovementOverride.NONE, 0.0D, shDefault.x(), shDefault.y(), shDefault.z());
        }
        YamlFieldReader r = node.reader(diag);
        PetMode mode = r.optNullable("follow-mode", PetsCoreConfig::decodePetMode);
        double hOff = r.opt("height-offset", YamlCodec.doubleRange(-8.0D, 8.0D), 0.0D);
        double sx = shDefault.x();
        double sy = shDefault.y();
        double sz = shDefault.z();
        YamlNode.Mapping sh = r.optMapping("shoulder-offset");
        if (sh != null) {
            YamlFieldReader shr = sh.reader(diag);
            sx = shr.opt("x", YamlCodec.doubleRange(-8.0D, 8.0D), sx);
            sy = shr.opt("y", YamlCodec.doubleRange(-8.0D, 8.0D), sy);
            sz = shr.opt("z", YamlCodec.doubleRange(-8.0D, 8.0D), sz);
            shr.warnUnknownKeys();
        }
        PetDefinition.MovementOverride ov = new PetDefinition.MovementOverride(
                mode,
                r.optNullable("comfort-radius", YamlCodec.doubleRange(0.2D, 16.0D)),
                r.optNullable("stop-radius", YamlCodec.doubleRange(0.1D, 16.0D)),
                r.optNullable("personal-radius", YamlCodec.doubleRange(0.0D, 12.0D)),
                r.optNullable("bobbing-amplitude", YamlCodec.doubleRange(0.0D, 2.0D)),
                r.optNullable("bobbing-frequency", YamlCodec.doubleRange(0.0D, 2.0D))
        );
        validateRadiiOverride(node, defaults.radii(), ov, diag);
        r.warnUnknownKeys();
        return new ParsedMovement(ov, hOff, sx, sy, sz);
    }

    private static void validateRadiiOverride(
            YamlNode.Mapping node,
            com.aether.pets.app.config.PetsRuntimeConfig.HoverRadii base,
            PetDefinition.MovementOverride ov,
            ConfigDiagnostics diag
    ) {
        double comfort = ov.comfortRadius() != null ? ov.comfortRadius() : base.comfortRadius();
        double stop = ov.stopRadius() != null ? ov.stopRadius() : base.stopRadius();
        double personal = ov.personalRadius() != null ? ov.personalRadius() : base.personalRadius();
        if (stop > comfort) {
            diag.error(node.span(), node.fullPath("stop-radius"),
                    "stop-radius (" + stop + ") must be <= comfort-radius (" + comfort + ")");
        }
        if (personal > stop) {
            diag.error(node.span(), node.fullPath("personal-radius"),
                    "personal-radius (" + personal + ") must be <= stop-radius (" + stop + ")");
        }
    }

    private static @Nullable Float parseNametagOverride(YamlNode.@Nullable Mapping node, ConfigDiagnostics diag) {
        if (node == null) {
            return null;
        }
        YamlFieldReader r = node.reader(diag);
        Float offset = r.optNullable("y-offset", YamlCodec.floatRange(-4.0F, 8.0F));
        r.warnUnknownKeys();
        return offset;
    }

    private static PetDefinition.BehaviorSpec parseBehavior(
            YamlNode.@Nullable Mapping interactNode,
            YamlNode.@Nullable Mapping actionsNode,
            PetsConfig config,
            ConfigDiagnostics diag
    ) {
        boolean interactable = true;
        float width = config.visual().interaction().hitbox().defaultWidth();
        float height = config.visual().interaction().hitbox().defaultHeight();
        if (interactNode != null) {
            YamlFieldReader ir = interactNode.reader(diag);
            interactable = ir.opt("enabled", YamlCodec.BOOL, true);
            YamlNode.Mapping hb = ir.optMapping("hitbox");
            if (hb != null) {
                YamlFieldReader hbr = hb.reader(diag);
                width = hbr.opt("width", YamlCodec.floatRange(0.1F, 8.0F), width);
                height = hbr.opt("height", YamlCodec.floatRange(0.1F, 8.0F), height);
            }
            ir.warnUnknownKeys();
        }
        String defaultAction = null;
        List<String> idle = List.of();
        if (actionsNode != null) {
            YamlFieldReader ar = actionsNode.reader(diag);
            defaultAction = ar.optNullable("default", YamlCodec.STRING);
            idle = ar.opt("idle", YamlCodec.STRING_LIST, List.of());
            ar.warnUnknownKeys();
        }
        return new PetDefinition.BehaviorSpec(interactable, width, height, idle, defaultAction);
    }

    private static Map<EquipmentSlot, ItemSpec> parseEquipment(YamlNode.@Nullable Mapping node, ConfigDiagnostics diag) {
        if (node == null || node.isEmpty()) {
            return Map.of();
        }
        Map<EquipmentSlot, ItemSpec> out = new EnumMap<>(EquipmentSlot.class);
        for (var entry : node.entries().entrySet()) {
            EquipmentSlot slot = EntityCapabilityTable.parseEquipmentSlot(entry.getKey());
            if (slot == null || !(entry.getValue() instanceof YamlNode.Mapping itemMap)) {
                diag.warn(entry.getValue().span(), entry.getValue().path(), "Invalid equipment entry '" + entry.getKey() + "'");
                continue;
            }
            ItemSpec spec = YamlItemParser.parse(itemMap.section(), diag);
            if (spec != null) {
                out.put(slot, spec);
            }
        }
        return out;
    }

    private static @Nullable SkinSource parseMenuSkull(YamlNode.Mapping menuMap) {
        YamlNode src = menuMap.child("skull-source");
        return src instanceof YamlNode.Scalar s ? SkinSource.parse(s.asString()) : null;
    }

    private static Map<String, Object> readRawMap(YamlNode.@Nullable Mapping node) {
        if (node == null || node.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>(node.entries().size());
        node.entries().forEach((k, v) -> {
            Object raw = v.rawValue();
            if (k != null && raw != null) {
                out.put(k, raw);
            }
        });
        return out;
    }

    private static AppearanceKind resolveKind(String rawType, EntityType entityType) {
        if (!"auto".equals(rawType)) {
            AppearanceKind explicit = APPEARANCE_KINDS.get(rawType.replace('-', '_'));
            if (explicit != null) {
                return explicit;
            }
        }
        return switch (entityType) {
            case PLAYER, MANNEQUIN -> AppearanceKind.PLAYER;
            case ARMOR_STAND -> AppearanceKind.ARMOR_STAND;
            case ITEM_DISPLAY -> AppearanceKind.ITEM_DISPLAY;
            case BLOCK_DISPLAY -> AppearanceKind.BLOCK_DISPLAY;
            default -> AppearanceKind.MOB;
        };
    }

    private static Display.Billboard parseBillboard(@Nullable Object raw) {
        if (raw instanceof Number n) {
            int idx = n.intValue();
            if (idx >= 0 && idx < BILLBOARDS.length) {
                return BILLBOARDS[idx];
            }
        }
        if (raw instanceof String s) {
            try {
                return Display.Billboard.valueOf(s.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return Display.Billboard.FIXED;
            }
        }
        return Display.Billboard.FIXED;
    }

    private static Map<String, EntityType> buildEntityIndex() {
        Map<String, EntityType> map = new HashMap<>(EntityType.values().length * 2);
        for (EntityType type : EntityType.values()) {
            map.put(type.name().toLowerCase(Locale.ROOT), type);
        }
        return Map.copyOf(map);
    }
}
