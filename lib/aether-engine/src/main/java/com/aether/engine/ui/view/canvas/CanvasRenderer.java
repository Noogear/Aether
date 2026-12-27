package com.aether.engine.ui.view.canvas;

import com.aether.engine.item.ItemSpriteResolver;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.SpriteRef;
import com.aether.engine.ui.view.canvas.CanvasElements.CanvasLayout;
import com.aether.engine.ui.view.canvas.CanvasElements.Element;
import com.aether.engine.ui.view.canvas.CanvasElements.ElementOverride;
import com.aether.engine.ui.view.canvas.CanvasElements.ElementStyle;
import com.aether.engine.ui.view.canvas.CanvasElements.ElementType;
import com.aether.engine.ui.view.canvas.CanvasElements.Rect;
import com.aether.engine.ui.view.canvas.CanvasElements.TextAlign;
import com.aether.engine.ui.view.canvas.CanvasProviders.Glyph;
import com.aether.engine.ui.view.canvas.PixelWidthMetrics.MeasuredLine;
import com.aether.engine.ui.view.dialog.DialogElements.BodyRenderContext;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonAction;
import com.aether.engine.ui.view.dialog.DialogElements.RenderedBody;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.object.PlayerHeadObjectContents;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;

/**
 * Composes a compiled {@link CanvasLayout} into a native MC 26.3 {@link RenderedBody} message
 * using {@link LineComposer}, pre-compiled static style expressions, cached white NineSlice GPU
 * tinting, {@link ItemSpriteResolver}, and L2 {@link CanvasService} SPIs.
 */
public final class CanvasRenderer {

    static final CanvasService DEFAULT_SERVICE = new CanvasService();

    record ResolvedNode(ElementStyle style, ButtonAction action) {}

    private final CanvasService service;
    private final boolean gridSnapOnly;
    private final LineComposer frame;
    private final CanvasPrimitives primitives;
    private final CanvasContainerRenderer containers;

    private CanvasRenderer(CanvasLayout layout, CanvasService service) {
        this.service = service;
        this.gridSnapOnly = layout.gridSnapOnly();
        this.frame = new LineComposer(
                layout.width(), layout.height(), layout.leftPadding(), layout.totalWidth(), service
        );
        this.primitives = new CanvasPrimitives(service, frame, layout.gridSnapOnly());
        this.containers = new CanvasContainerRenderer(this);
    }

    /** Composes {@code layout} for {@code ctx} into a single {@link RenderedBody} list. */
    public static List<RenderedBody> composeBody(
            CanvasLayout layout, BodyRenderContext ctx, CanvasService service
    ) {
        Component composed = composeComponent(layout, ctx, service);
        return List.of(new RenderedBody(composed, Math.min(1024, layout.totalWidth() + 8)));
    }

    /** Composes {@code layout} into its multi-line Adventure {@link Component}. */
    public static Component composeComponent(
            CanvasLayout layout, BodyRenderContext ctx, CanvasService service
    ) {
        CanvasRenderer composer = new CanvasRenderer(layout, service);
        List<Element> roots = layout.elements();
        for (int i = 0, n = roots.size(); i < n; i++) {
            composer.drawElement(roots.get(i), 0, 0, ctx);
        }
        return composer.frame.compose();
    }

    CanvasService service() { return service; }
    CanvasPrimitives primitives() { return primitives; }

    void drawElement(Element element, int originX, int originY, BodyRenderContext ctx) {
        if (!ctx.testCondition(element.data().condition())) return;
        Rect b = element.bounds();
        int x = originX + b.x();
        int y = originY + b.y();
        ElementType type = element.type();
        if (type == ElementType.LIST) {
            containers.drawList(element, x, y, ctx);
            return;
        }
        if (type == ElementType.BUBBLE_LIST) {
            containers.drawBubbleList(element, x, y, ctx);
            return;
        }
        if (type == ElementType.GRID) {
            containers.drawGrid(element, x, y, ctx);
            return;
        }
        ResolvedNode node = resolveNode(element, ctx);
        ClickEvent<?> click = ctx.clickEvent(node.action());
        HoverEvent<Component> hover = node.style().tooltip().resolve(ctx);
        drawLeaf(type, node.style(), x, y, b.width(), b.height(), click, hover, ctx);
        List<Element> children = element.children();
        for (int i = 0, n = children.size(); i < n; i++) {
            drawElement(children.get(i), x, y, ctx);
        }
    }

    private void drawLeaf(
            ElementType type, ElementStyle style, int x, int y, int width, int height,
            @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover, BodyRenderContext ctx
    ) {
        switch (type) {
            case PANEL -> drawPanel(style, x, y, width, height, click, hover, ctx);
            case IMAGE -> drawImage(style, x, y, width, click, hover, ctx);
            case HEAD -> drawHead(style, x, y, width, height, click, hover, ctx);
            case ITEM -> drawItem(style, x, y, width, height, click, hover, ctx);
            case PROGRESS_BAR -> drawProgressBar(style, x, y, width, height, click, hover, ctx);
            case BUTTON -> drawButton(style, x, y, width, height, click, hover, ctx);
            case BADGE -> drawBadge(style, x, y, width, height, click, hover, ctx);
            case TEXT -> drawTextBlock(style, x, y, width, height, click, hover, ctx);
            case LIST, BUBBLE_LIST, GRID -> throw new IllegalStateException("Container handled earlier: " + type);
        }
    }

    private void drawPanel(
            ElementStyle style, int x, int y, int width, int height,
            @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover, BodyRenderContext ctx
    ) {
        String id = style.glyph().resolve(ctx);
        TextColor tint = style.color().resolve(ctx);
        TextColor borderTint = style.borderColor().resolve(ctx);
        boolean drew = primitives.drawNineSlice(id, x, y, width, height, tint, click, hover)
                || primitives.drawSingleGlyph(id, x, y, width, tint, click, hover);
        if (borderTint != null) drew |= primitives.drawBuiltinBorder(x, y, width, height, borderTint, click, hover);
        if (!drew && (click != null || hover != null)) primitives.drawHitArea(x, y, width, height, click, hover);
    }

    private void drawImage(
            ElementStyle style, int x, int y, int width,
            @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover, BodyRenderContext ctx
    ) {
        String id = style.glyph().resolve(ctx);
        TextColor tint = style.color().resolve(ctx);
        if (primitives.drawSingleGlyph(id, x, y, width, tint, click, hover)) return;
        String clean = id.regionMatches(true, 0, "sprite:", 0, 7) ? id.substring(7).strip() : id;
        SpriteRef ref = SpriteRef.parse(clean);
        if (ref != null) primitives.drawObject(ref.toComponent(), x, y, width, click, hover);
    }

    private void drawHead(
            ElementStyle style, int x, int y, int width, int height,
            @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover, BodyRenderContext ctx
    ) {
        String target = style.glyph().resolve(ctx);
        if (primitives.drawSingleGlyph("head/" + target, x, y, width, null, click, hover)
                || primitives.drawSingleGlyph(target, x, y, width, null, click, hover)) {
            return;
        }
        Component head = resolveHeadComponent(target, ctx);
        if (head != null) {
            primitives.drawObject(head, x, y, width, click, hover);
        } else if (!target.isEmpty()) {
            Component fallback = Component.text("[" + target + "]");
            primitives.drawLines(List.of(new MeasuredLine(fallback, service.metrics().width(fallback))),
                    x, y, width, height, click, hover, TextAlign.LEFT);
        }
    }

    private void drawItem(
            ElementStyle style, int x, int y, int width, int height,
            @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover, BodyRenderContext ctx
    ) {
        String itemId = style.glyph().resolve(ctx);
        if (!itemId.isEmpty() && (primitives.drawSingleGlyph("item/" + itemId, x, y, width, null, click, hover)
                || primitives.drawSingleGlyph(itemId, x, y, width, null, click, hover))) {
            return;
        }
        Component sprite = !itemId.isEmpty()
                ? ItemSpriteResolver.resolveId(itemId, ctx.items())
                : ctx.resolveParamComponent("item.sprite");
        if (sprite != null) {
            primitives.drawObject(sprite, x, y, width, click, hover);
        } else if (!itemId.isEmpty()) {
            Component fallback = Component.text(itemId);
            primitives.drawLines(List.of(new MeasuredLine(fallback, service.metrics().width(fallback))),
                    x, y, width, height, click, hover, TextAlign.LEFT);
        }
    }

    private void drawProgressBar(
            ElementStyle style, int x, int y, int width, int height,
            @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover, BodyRenderContext ctx
    ) {
        String id = style.glyph().resolve(ctx);
        TextColor bgTint = style.color().resolve(ctx);
        TextColor fillTint = style.borderColor().resolve(ctx);
        if (!primitives.drawNineSlice(id, x, y, width, height, bgTint, click, hover)) {
            primitives.drawSingleGlyph(id, x, y, width, bgTint, click, hover);
        }
        int fillWidth = (int) Math.round(width * style.value().resolve(ctx));
        if (fillWidth <= 0) return;
        int queryY = gridSnapOnly ? (y / 9) * 9 : y;
        Glyph fill = service.resolveGlyph(id + "/fill", queryY);
        if (fill != null && fill.advance() > 0) {
            primitives.drawRepeatedGlyph(fill, x, y, fillWidth, fillTint, click, hover);
            return;
        }
        if (fillWidth >= 16 && height >= 16) {
            String fillSkin = id.isEmpty() ? WhiteNineSlice.BUILTIN_PILL : id;
            primitives.drawNineSlice(fillSkin, x, y, fillWidth, height,
                    fillTint != null ? fillTint : NamedTextColor.GREEN, click, hover);
        }
    }

    private void drawButton(
            ElementStyle style, int x, int y, int width, int height,
            @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover, BodyRenderContext ctx
    ) {
        String id = style.glyph().resolve(ctx);
        TextColor tint = style.color().resolve(ctx);
        TextColor borderTint = style.borderColor().resolve(ctx);
        boolean drew = primitives.drawNineSlice(id, x, y, width, height, tint, click, hover)
                || primitives.drawSingleGlyph(id, x, y, width, tint, click, hover);
        if (borderTint != null) drew |= primitives.drawBuiltinBorder(x, y, width, height, borderTint, click, hover);
        if (!drew && (click != null || hover != null)
                && !primitives.drawSingleGlyph(id + "/hit", x, y, width, null, click, hover)) {
            primitives.drawHitArea(x, y, width, height, click, hover);
        }
        if (!style.text().raw().isEmpty()) {
            TextAlign align = style.align().resolve(ctx);
            Component content = renderStyledText(style.text(), ctx);
            primitives.drawLines(service.metrics().wrapMeasured(content, width), x, y, width, height,
                    click, hover, align != null ? align : TextAlign.CENTER);
        }
    }

    private void drawBadge(
            ElementStyle style, int x, int y, int width, int height,
            @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover, BodyRenderContext ctx
    ) {
        String id = style.glyph().resolve(ctx);
        TextColor tint = style.color().resolve(ctx);
        TextColor borderTint = style.borderColor().resolve(ctx);
        Component content = renderStyledText(style.text(), ctx);
        int badgeW = Math.min(width, Math.max(16, service.metrics().width(content) + 8));
        boolean drew = primitives.drawNineSlice(id, x, y, badgeW, height, tint, click, hover)
                || primitives.drawSingleGlyph(id, x, y, badgeW, tint, click, hover);
        if (borderTint != null) drew |= primitives.drawBuiltinBorder(x, y, badgeW, height, borderTint, click, hover);
        if (!drew && (click != null || hover != null)) primitives.drawHitArea(x, y, badgeW, height, click, hover);
        primitives.drawLines(service.metrics().wrapMeasured(content, Math.max(1, badgeW - 8)),
                x + 4, y, Math.max(1, badgeW - 8), height, click, hover, TextAlign.CENTER);
    }

    private void drawTextBlock(
            ElementStyle style, int x, int y, int width, int height,
            @Nullable ClickEvent<?> click, @Nullable HoverEvent<Component> hover, BodyRenderContext ctx
    ) {
        if (style.text().raw().isEmpty()) return;
        Component content = renderStyledText(style.text(), ctx);
        TextAlign align = style.align().resolve(ctx);
        primitives.drawLines(service.metrics().wrapMeasured(content, width), x, y, width, height,
                click, hover, align != null ? align : TextAlign.LEFT);
    }

    ResolvedNode resolveNode(Element element, BodyRenderContext ctx) {
        ElementStyle style = element.data().style();
        ButtonAction action = element.data().actions();
        List<ElementOverride> overrides = element.data().overrides();
        for (int i = 0, n = overrides.size(); i < n; i++) {
            ElementOverride ov = overrides.get(i);
            if (!ctx.testCondition(ov.condition())) continue;
            style = ov.patch().applyTo(style);
            if (ov.explicitActions()) action = ov.actions();
            break;
        }
        return new ResolvedNode(style, action);
    }

    Component renderStyledText(CompiledRichText template, BodyRenderContext ctx) {
        Component rendered = template.isStatic() ? template.staticComponent() : ctx.renderText(template);
        return service.replaceEmojis(rendered, ctx.viewer());
    }

    private static @Nullable Component resolveHeadComponent(String target, BodyRenderContext ctx) {
        if (target.isEmpty() || target.equalsIgnoreCase(ctx.viewer().getName())) {
            return ItemSpriteResolver.playerHead(ctx.viewer());
        }
        UUID parsed = tryParseUuid(target);
        if (parsed != null) return ItemSpriteResolver.playerHead(parsed);
        return PlayerHeadObjectContents.isValidName(target) ? ItemSpriteResolver.playerHead(target) : null;
    }

    private static @Nullable UUID tryParseUuid(String raw) {
        if (raw.length() != 36) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
