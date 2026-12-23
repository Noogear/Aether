package com.aether.pets.app.pet;

import com.aether.engine.scene.DisplayStyle;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.SafeMiniMessage;
import com.aether.engine.text.TextParams;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.app.config.PetsCoreConfig;
import com.aether.pets.app.config.PetsVisualConfig;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Compiles and renders floating {@code TextDisplay} pet nametags using {@link CompiledRichText},
 * {@link SafeMiniMessage}, {@link TextParams}, and optional owner-thread placeholder sampling.
 */
public final class PetNametagController {

    /** Result of validating a player-supplied pet nickname. */
    public sealed interface NicknameValidation permits NicknameValidation.Valid, NicknameValidation.Invalid {
        record Valid(String canonicalRaw, String plainText, Component component) implements NicknameValidation {}
        record Invalid(String reason, String detail) implements NicknameValidation {}
    }

    private final CompiledRichText format;
    private final PetsVisualConfig.NametagConfig config;
    private final SceneSpec.TextStyle textStyle;
    private final boolean parseExternalPlaceholders;
    private final boolean allowMiniMessage;

    private volatile @Nullable String nickname;
    private volatile boolean visible;
    private @Nullable String[] lastPapiValues;
    private @Nullable TextParams params;
    private SceneSpec.@Nullable TextNode prepared;
    private volatile SceneSpec.@Nullable TextNode desired;
    private final AtomicBoolean queued = new AtomicBoolean();
    private volatile @Nullable Component cachedComponent;
    private @Nullable Component displayName;

    public PetNametagController(
            PetsVisualConfig.NametagConfig config, boolean parseExternalPlaceholders, boolean allowMiniMessage
    ) {
        this.config = Objects.requireNonNull(config, "config");
        this.format = CompiledRichText.compile(config.format());
        this.textStyle = buildTextStyle(config);
        this.parseExternalPlaceholders = parseExternalPlaceholders;
        this.allowMiniMessage = allowMiniMessage;
    }

    public @Nullable String nickname() { return nickname; }
    boolean allowsColor() { return allowMiniMessage; }
    public boolean isVisible() { return visible; }
    public boolean requiresPlaceholderSampling() { return parseExternalPlaceholders && format.hasPlaceholders(); }

    /** Updates target nickname and visibility state, invalidating cached component text when changed. */
    public void updateState(@Nullable String nextNickname, boolean nextVisible) {
        if (!Objects.equals(this.nickname, nextNickname)) {
            this.nickname = nextNickname;
            this.cachedComponent = null;
            params = null;
        }
        this.visible = nextVisible;
    }

    /** Refreshes external placeholder values safely on the owner entity thread when templates use them. */
    public boolean sampleOnOwnerThread(Player owner, @Nullable PlaceholderService placeholders) {
        if (!requiresPlaceholderSampling() || placeholders == null) {
            return false;
        }
        String[] values = lastPapiValues;
        boolean first = values == null;
        if (first) values = new String[format.placeholderCount()];
        if (!format.sampleInto(placeholders, owner, owner, values) && !first) return false;
        lastPapiValues = values;
        this.cachedComponent = null;
        return true;
    }

    /** Builds the rendered Adventure {@link Component} for the pet's current nickname and owner. */
    public Component renderComponent(
            PetDefinition definition, String ownerName, @Nullable Player owner, @Nullable PlaceholderService placeholders
    ) {
        Component cached = cachedComponent;
        if (cached != null) {
            return cached;
        }
        if (displayName == null) displayName = CompiledRichText.compile(definition.displayName()).staticComponent();
        Component displayComp = displayName;
        boolean hasCustomNick = nickname != null && !nickname.isBlank();
        if (!hasCustomNick && !config.applyWithoutNickname()) {
            cachedComponent = displayComp;
            return displayComp;
        }
        if (params == null) params = buildParams(definition, ownerName, displayComp, hasCustomNick);
        if (lastPapiValues == null && owner != null) sampleOnOwnerThread(owner, placeholders);
        Component rendered = format.renderSampled(lastPapiValues, params);
        cachedComponent = rendered;
        return rendered;
    }

    /** Validates untrusted player nickname text using {@link SafeMiniMessage}, regex, and blocked-word rules. */
    public static NicknameValidation validateNickname(@Nullable String raw, PetsCoreConfig.NicknameConfig cfg) {
        Objects.requireNonNull(cfg, "cfg");
        SafeMiniMessage.SafeProfile profile = cfg.allowMiniMessage()
                ? SafeMiniMessage.SafeProfile.SAFE_USER
                : SafeMiniMessage.SafeProfile.PLAIN;
        int maxRaw = Math.max(cfg.maxLength() * 4, 256);
        SafeMiniMessage.ParseResult parsed = SafeMiniMessage.parseAndValidate(
                profile, raw, cfg.minLength(), cfg.maxLength(), maxRaw
        );
        return switch (parsed) {
            case SafeMiniMessage.ParseResult.Rejected rej ->
                    new NicknameValidation.Invalid(rej.reason().name(), rej.measuredLength() + "/" + rej.limit());
            case SafeMiniMessage.ParseResult.Ok ok -> validatePlainContent(ok, cfg);
        };
    }

    /** Builds the mounted {@link SceneSpec.TextNode} with scale floor and Y offset applied. */
    public SceneSpec.TextNode buildNode(
            PetDefinition definition,
            double petScale,
            float primaryEyeHeight,
            boolean markerArmorStand,
            String ownerName,
            @Nullable Player owner,
            @Nullable PlaceholderService placeholders
    ) {
        float scale = computeScale(petScale, config.scale());
        float yOffset = computeYOffset(definition, primaryEyeHeight, markerArmorStand, config.offsets());
        SceneSpec.DisplayTransform transform = new SceneSpec.DisplayTransform(
                SceneSpec.ZERO_VEC,
                new Vector3f(0.0F, yOffset, 0.0F),
                new Vector3f(scale, scale, scale),
                SceneSpec.IDENTITY_QUAT,
                config.billboard(),
                1.0F,
                2,
                3
        );
        Component text = renderComponent(definition, ownerName, owner, placeholders);
        prepared = new SceneSpec.TextNode(text, transform, textStyle, DisplayStyle.DEFAULT);
        desired = visible ? prepared : null;
        return prepared;
    }

    /** Computes nametag scale clamped above {@code minScale}. */
    public static float computeScale(double petScale, PetsVisualConfig.NametagScale scaleCfg) {
        return Math.max(scaleCfg.minScale(), (float) petScale + scaleCfg.scaleBonus());
    }

    /** Parses background color syntax ({@code transparent}, {@code default}, {@code #RRGGBB}, {@code #AARRGGBB}). */
    public static int parseBackgroundArgb(String raw) {
        if (raw == null || raw.isBlank() || "transparent".equalsIgnoreCase(raw.trim())) {
            return 0;
        }
        String text = raw.trim();
        if (text.startsWith("#")) {
            text = text.substring(1);
        }
        try {
            if (text.length() == 6) {
                return 0xFF000000 | Integer.parseUnsignedInt(text, 16);
            }
            if (text.length() == 8) {
                return (int) Long.parseUnsignedLong(text, 16);
            }
        } catch (NumberFormatException ignored) {
            return 0;
        }
        return 0;
    }

    private TextParams buildParams(
            PetDefinition definition, String ownerName, Component displayComp, boolean hasCustomNick
    ) {
        String customNick = hasCustomNick ? Objects.requireNonNull(nickname) : null;
        Map<String, String> untrustedValues = (customNick != null && !allowMiniMessage)
                ? Map.of("pet.nickname", customNick, "pet.owner", ownerName)
                : Map.of("pet.owner", ownerName);
        TextParams untrusted = TextParams.ofUntrustedMap(untrustedValues);
        Component nickComp = customNick == null
                ? displayComp
                : (allowMiniMessage ? SafeMiniMessage.deserialize(SafeMiniMessage.SafeProfile.SAFE_USER, customNick) : null);
        String petId = definition.id();
        TextParams trusted = new TextParams() {
            @Override
            public @Nullable String string(String key) {
                return "pet.id".equals(key) ? petId : null;
            }

            @Override
            public @Nullable Component component(String key) {
                if ("pet.name".equals(key)) {
                    return displayComp;
                }
                return "pet.nickname".equals(key) ? nickComp : null;
            }
        };
        return TextParams.layered(trusted, untrusted);
    }

    private static NicknameValidation validatePlainContent(
            SafeMiniMessage.ParseResult.Ok ok, PetsCoreConfig.NicknameConfig cfg
    ) {
        if (cfg.pattern() != null && !cfg.pattern().matcher(ok.plainText()).matches()) {
            return new NicknameValidation.Invalid("PATTERN_MISMATCH", cfg.allowedPattern());
        }
        String lowerPlain = ok.plainText().toLowerCase(Locale.ROOT);
        for (String blocked : cfg.blockedWords()) {
            if (!blocked.isBlank() && lowerPlain.contains(blocked.toLowerCase(Locale.ROOT))) {
                return new NicknameValidation.Invalid("BLOCKED_WORD", blocked);
            }
        }
        return new NicknameValidation.Valid(ok.canonicalRaw(), ok.plainText(), ok.component());
    }

    private static float computeYOffset(
            PetDefinition def, float primaryEyeHeight, boolean marker, PetsVisualConfig.NametagOffsets offsets
    ) {
        Float override = def.visual().nametagYOffsetOverride();
        if (override != null) {
            return override;
        }
        float extra = marker ? offsets.markerYOffset() : offsets.yOffset();
        return Math.max(0.1F, primaryEyeHeight * (float) def.visual().scale() * 0.45F + extra);
    }

    private static SceneSpec.TextStyle buildTextStyle(PetsVisualConfig.NametagConfig cfg) {
        var vis = cfg.visual();
        boolean useDefaultBg = "default".equalsIgnoreCase(vis.backgroundColor().trim());
        int bgArgb = useDefaultBg ? 0x40000000 : parseBackgroundArgb(vis.backgroundColor());
        return new SceneSpec.TextStyle(
                bgArgb,
                cfg.lineWidth(),
                (byte) vis.textOpacity(),
                vis.shadow(),
                vis.seeThrough(),
                useDefaultBg,
                TextDisplay.TextAlignment.CENTER
        );
    }

    /** Called on the entity region. Reuse the initial transform and only publish a changed render. */
    void publish(PetSceneFactory.SpawnContext ctx, PetSceneFactory.RuntimeDeps deps, AtomicBoolean active) {
        if (visible) {
            var text = renderComponent(ctx.template().definition(), ctx.owner().name(), null, null);
            var previous = Objects.requireNonNull(prepared);
            if (!previous.text().equals(text)) prepared = previous.withText(text);
        }
        var next = visible ? prepared : null;
        if (next == desired) return;
        desired = next;
        refresh(ctx, deps, active);
    }

    void refresh(PetSceneFactory.SpawnContext ctx, PetSceneFactory.RuntimeDeps deps, AtomicBoolean active) {
        if (!queued.compareAndSet(false, true)) return;
        deps.loops().executeFor(ctx.owner().uuid(), () -> {
            queued.set(false);
            if (!active.get()) return;
            var node = desired;
            if (node != null) ctx.scene().updateNode(1, node);
            ctx.scene().setNodeVisible(1, node != null);
        });
    }
}
