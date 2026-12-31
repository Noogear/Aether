package com.aether.pets.app.appearance;

import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.Component;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.WeightedPool;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlInheritance;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.item.YamlItemParser;
import com.aether.engine.skin.SkinSource;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.api.PetService;
import com.aether.pets.app.config.PetsConfig;
import com.aether.pets.app.config.PetsRuntimeConfig;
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
import java.util.function.Function;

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
            boolean glowing, @Nullable Float eyeHeight
    ) {}

    /** ArmorStand rig flags overriding global defaults. */
    public record ArmorStandOptions(boolean small, boolean arms, @Nullable Boolean marker) {}

    /** Visual options and prototypes resolved when the catalog is loaded. */
    public record RenderOptions(DisplayOptions displayOptions, ArmorStandOptions armorStandOptions,
                                PetAppearanceCompiler.DisplayAssets assets) {}

    /** Parsed template combining public {@link PetDefinition} metadata with appearance assets. */
    public record CompiledPetTemplate(
            PetDefinition definition,
            AppearanceKind kind,
            @Nullable ItemSpec menuItem,
            @Nullable SkinSource menuSkullSource,
            @Nullable SkinSource skinSource,
            Map<EquipmentSlot, ItemSpec> templateEquipment,
            RenderOptions render,
            WeightedPool idlePool
    ) {
        public CompiledPetTemplate {
            templateEquipment = templateEquipment.isEmpty() ? Map.of() : Collections.unmodifiableMap(new EnumMap<>(templateEquipment));
        }
    }

    /** Immutable snapshot of all loaded pet templates indexed by lowercase ID. */
    public record PetCatalog(Map<String, CompiledPetTemplate> byId, List<PetDefinition> definitions, long revision) {
        public @Nullable CompiledPetTemplate find(String petId) {
            return byId.get(petId.toLowerCase(Locale.ROOT));
        }
    }

    private static final YamlItemParser.ParseOptions MENU_ITEM_OPTIONS =
            new YamlItemParser.ParseOptions(null, Set.of("skull-source"), false, false);
    private static final Display.Billboard[] BILLBOARDS = Display.Billboard.values();
    private static final Map<String, EntityType> ENTITY_TYPES = buildEntityIndex();
    private static final YamlCodec<ItemDisplay.ItemDisplayTransform> ITEM_TRANSFORM_CODEC =
            YamlCodec.enumOf(ItemDisplay.ItemDisplayTransform.class);
    private static final Map<String, AppearanceKind> APPEARANCE_KINDS = appearanceKinds();

    private static Map<String, AppearanceKind> appearanceKinds() {
        var types = new java.util.HashMap<String, AppearanceKind>();
        for (var kind : AppearanceKind.values()) types.put(kind.name().toLowerCase(java.util.Locale.ROOT), kind);
        types.put("mannequin", AppearanceKind.PLAYER);
        types.put("armorstand", AppearanceKind.ARMOR_STAND);
        return Map.copyOf(types);
    }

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
        return compilePack(fileSections, config, revision, diagnostics, ignored -> null);
    }

    public static PetCatalog compilePack(Map<String, YamlSection> fileSections, PetsConfig config, long revision,
            ConfigDiagnostics diagnostics, Function<String, PetService.AppearanceFactory> factories) {
        Objects.requireNonNull(fileSections, "fileSections");
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(diagnostics, "diagnostics");
        Map<String, YamlSection> resolved = YamlInheritance.resolvePack(fileSections, "pets", true, diagnostics);
        Map<String, CompiledPetTemplate> compiled = new LinkedHashMap<>(resolved.size());
        List<PetDefinition> defs = new ArrayList<>(resolved.size());
        for (var entry : resolved.entrySet()) {
            YamlNode node = entry.getValue().asNode();
            if (entry.getKey().isBlank() || entry.getKey().length() > 128) {
                diagnostics.error(node.span(), node.path(), "Pet ID must contain 1 to 128 characters");
                continue;
            }
            if (!(node instanceof YamlNode.Mapping petNode)) {
                diagnostics.error(node.span(), node.path(), "Expected YAML mapping for pet '" + entry.getKey() + "'");
                continue;
            }
            CompiledPetTemplate template = parseTemplate(entry.getKey(), petNode, config, diagnostics, factories);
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
            String id, YamlNode.Mapping node, PetsConfig config, ConfigDiagnostics diag,
            Function<String, PetService.AppearanceFactory> factories
    ) {
        YamlFieldReader r = node.reader(diag);
        String customName = r.opt("display-name", YamlCodec.STRING, "");
        Component displayName = customName.isBlank() ? Component.translatable("aether.pets.names." + id).fallback(id)
                : MiniMessage.miniMessage().deserialize(customName);
        String permission = r.opt("permission", YamlCodec.STRING, "aetherpets.pet." + id.toLowerCase(Locale.ROOT));
        YamlNode.Mapping appMap = r.optMapping("appearance");
        if (appMap == null) {
            diag.error(node.span(), node.fullPath("appearance"), "Missing required 'appearance' section");
            return null;
        }
        ParsedAppearance app = parseAppearance(id, appMap, config, diag, factories);
        if (app == null) {
            return null;
        }
        YamlNode.Mapping menuMap = r.optMapping("menu-item");
        ItemSpec menuItem = menuMap != null ? YamlItemParser.parse(menuMap.section(), diag, MENU_ITEM_OPTIONS) : null;
        SkinSource menuSkull = menuMap != null ? parseMenuSkull(menuMap, diag) : null;
        var move = PetsRuntimeConfig.parseMovementOverride(r.optMapping("movement"), config, diag);
        Float tagOffset = parseNametagOverride(r.optMapping("nametag"), diag);
        PetDefinition.BehaviorSpec behavior = parseBehavior(
                r.optMapping("interaction"), r.optMapping("actions"), config, diag
        );
        PetDefinition def = new PetDefinition(
                id, displayName, permission,
                app.spec,
                new PetDefinition.VisualSpec(app.scale, move.heightOffset(), move.sx(), move.sy(), move.sz(), tagOffset),
                behavior, move.override()
        );
        r.warnUnknownKeys();
        return new CompiledPetTemplate(def, app.kind, menuItem, menuSkull, app.skin, app.equipment,
                new RenderOptions(app.display, app.stand, PetAppearanceCompiler.prepare(app.kind, menuItem, app.display)),
                WeightedPool.parseList(def.behavior().idleActions(), diag));
    }

    private record ParsedAppearance(
            AppearanceKind kind, PetDefinition.AppearanceSpec spec, double scale, @Nullable SkinSource skin,
            Map<EquipmentSlot, ItemSpec> equipment, DisplayOptions display, ArmorStandOptions stand
    ) {}

    private static @Nullable ParsedAppearance parseAppearance(
            String id, YamlNode.Mapping appNode, PetsConfig config, ConfigDiagnostics diag,
            Function<String, PetService.AppearanceFactory> factories
    ) {
        YamlFieldReader r = appNode.reader(diag);
        String entityRaw = r.req("entity", YamlCodec.NON_BLANK_STRING);
        EntityType entityType = resolveEntityType(entityRaw);
        if (entityType == null) {
            diag.error(appNode.span(), appNode.fullPath("entity"), "Unknown entity type '" + entityRaw + "' in pet '" + id + "'");
            return null;
        }
        String rawType = r.opt("type", YamlCodec.STRING, "auto").trim().toLowerCase(Locale.ROOT);
        boolean baby = r.opt("baby", YamlCodec.BOOL, false);
        Map<String, Object> props = readRawMap(r.optMapping("properties"));
        var spec = compileAppearance(id, new PetDefinition.AppearanceSpec(rawType, entityType, baby, props), factories);
        entityType = spec.entityType();
        rawType = spec.type();
        AppearanceKind kind = resolveKind(rawType, entityType);
        double scale = r.opt("scale", YamlCodec.doubleRange(0.05D, 16.0D), config.core().settings().scale().defaultScale());
        boolean visible = r.opt("visible", YamlCodec.BOOL, true);
        boolean glowing = r.opt("glowing", YamlCodec.BOOL, false);
        ArmorStandOptions stand = parseStand(r);
        SkinSource skin = skin(r);
        Map<EquipmentSlot, ItemSpec> equip = parseEquipment(r.optMapping("equipment"), diag);
        DisplayOptions display = parseDisplayOptions(r, spec.properties(), config, visible, glowing, appNode, diag);
        r.warnUnknownKeys();
        var resolved = new PetDefinition.AppearanceSpec(kind.name().toLowerCase(Locale.ROOT), entityType,
                spec.baby(), spec.properties());
        return new ParsedAppearance(kind, resolved, scale, skin, equip, display, stand);
    }

    private static DisplayOptions parseDisplayOptions(
            YamlFieldReader r, Map<String, Object> props, PetsConfig config, boolean visible, boolean glowing,
            YamlNode.Mapping appNode, ConfigDiagnostics diag
    ) {
        ItemDisplay.ItemDisplayTransform transform = r.opt(
                "item-display-transform", ITEM_TRANSFORM_CODEC, config.visual().visual().itemDisplayTransform()
        );
        int interp = r.opt("interpolation-duration", YamlCodec.intRange(0, 40), config.visual().visual().displayInterpolationDuration());
        Display.Billboard billboard = parseBillboard(props.get("billboard"), appNode, diag);
        Object blockVal = props.get("block");
        String blockSpec = blockVal != null ? blockVal.toString() : null;
        return new DisplayOptions(billboard, transform, interp, blockSpec, visible, glowing,
                r.optNullable("eye-height", YamlCodec.floatRange(0.01F, 32F)));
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

    private static @Nullable SkinSource parseMenuSkull(YamlNode.Mapping menuMap, ConfigDiagnostics diag) {
        YamlNode src = menuMap.child("skull-source");
        if (!(src instanceof YamlNode.Scalar s)) return null;
        try {
            return SkinSource.parse(s.asString());
        } catch (IllegalArgumentException ex) {
            diag.error(s.span(), s.path(), ex.getMessage());
            return null;
        }
    }

    private static Map<String, Object> readRawMap(YamlNode.@Nullable Mapping node) {
        if (node == null || node.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>(node.entries().size());
        node.entries().forEach((k, v) -> {
            Object raw = v.rawValue();
            if (raw != null) {
                out.put(k, raw);
            }
        });
        return out;
    }

    public static AppearanceKind resolveKind(String rawType, EntityType entityType) {
        if (!"auto".equals(rawType)) {
            AppearanceKind explicit = APPEARANCE_KINDS.get(rawType.replace('-', '_'));
            if (explicit == null) {
                throw new IllegalArgumentException("Unknown appearance type: " + rawType);
            }
            return explicit;
        }
        return switch (entityType) {
            case PLAYER, MANNEQUIN -> AppearanceKind.PLAYER;
            case ARMOR_STAND -> AppearanceKind.ARMOR_STAND;
            case ITEM_DISPLAY -> AppearanceKind.ITEM_DISPLAY;
            case BLOCK_DISPLAY -> AppearanceKind.BLOCK_DISPLAY;
            default -> AppearanceKind.MOB;
        };
    }

    private static PetDefinition.AppearanceSpec compileAppearance(String id, PetDefinition.AppearanceSpec input,
            Function<String, PetService.AppearanceFactory> factories) {
        if (!input.type().contains(":")) return input;
        var factory = Objects.requireNonNull(factories.apply(input.type()), "Unknown appearance " + input.type());
        return factory.compile(id, input);
    }

    private static @Nullable SkinSource skin(YamlFieldReader r) {
        String rawSkin = r.opt("skin", YamlCodec.STRING, "");
        SkinSource skin;
        try {
            skin = SkinSource.parse(rawSkin);
        } catch (IllegalArgumentException ex) {
            r.diagnostics().error(r.mapping().span(), r.mapping().fullPath("skin"), ex.getMessage());
            return null;
        }
        String signature = r.optNullable("skin-signature", YamlCodec.STRING);
        if (signature != null && skin instanceof SkinSource.Texture texture) {
            skin = new SkinSource.Texture(texture.value(), signature);
        }
        return skin;
    }

    private static ArmorStandOptions parseStand(YamlFieldReader r) {
        return new ArmorStandOptions(
                r.opt("small", YamlCodec.BOOL, true),
                r.opt("arms", YamlCodec.BOOL, true),
                r.optNullable("marker", YamlCodec.BOOL)
        );
    }

    private static Display.Billboard parseBillboard(@Nullable Object raw, YamlNode.Mapping appNode, ConfigDiagnostics diag) {
        if (raw == null) return Display.Billboard.FIXED;
        if (raw instanceof Number n) {
            int idx = n.intValue();
            if (idx >= 0 && idx < BILLBOARDS.length) return BILLBOARDS[idx];
            diag.error(appNode.span(), appNode.fullPath("properties.billboard"), "Billboard index out of range: " + idx);
            return Display.Billboard.FIXED;
        }
        if (raw instanceof String s) {
            try {
                return Display.Billboard.valueOf(s.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                diag.error(appNode.span(), appNode.fullPath("properties.billboard"), "Unknown billboard '" + s + "'");
                return Display.Billboard.FIXED;
            }
        }
        diag.error(appNode.span(), appNode.fullPath("properties.billboard"), "Expected billboard string or index");
        return Display.Billboard.FIXED;
    }

    private static Map<String, EntityType> buildEntityIndex() {
        Map<String, EntityType> map = new HashMap<>(EntityType.values().length * 2);
        for (EntityType type : EntityType.values()) map.put(type.name().toLowerCase(Locale.ROOT), type);
        return Map.copyOf(map);
    }
}
