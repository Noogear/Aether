package com.aether.engine.text;

import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.CompiledPlaceholderTemplate.CompiledToken;
import com.aether.engine.text.CompiledRichText.LiteralPart;
import com.aether.engine.text.CompiledRichText.PapiPart;
import com.aether.engine.text.CompiledRichText.ParamPart;
import com.aether.engine.text.CompiledRichText.Part;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.Context;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.ArgumentQueue;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Package-private single-pass scanner, synthetic-tag builder, and {@code <item_sprite:id>}
 * tag resolver for {@link CompiledRichText}.
 */
final class RichTextCompiler {

    static final String SYNTHETIC_TAG_PREFIX = "__ap";
    static final CompiledToken[] EMPTY_TOKENS = new CompiledToken[0];
    static final String ITEM_SPRITE_OPEN = "<item_sprite:";
    static final TagResolver ITEM_SPRITE_RESOLVER = TagResolver.resolver("item_sprite", RichTextCompiler::resolveItemSpriteTag);

    record CompiledParts(
            Part[] parts,
            CompiledToken[] papiTokens,
            boolean hasParams,
            boolean hasSpriteTag,
            boolean hasDynamicSprite,
            boolean requiresViewer,
            @Nullable String pureParamKey,
            String syntheticTemplate
    ) {}

    private RichTextCompiler() {}

    static CompiledParts compile(String raw) {
        int spritePos = raw.indexOf(ITEM_SPRITE_OPEN);
        boolean hasSprite = spritePos >= 0;
        boolean dynamicSprite = hasSprite && hasDynamicSpriteTag(raw, spritePos);
        if (raw.indexOf('%') < 0 && raw.indexOf('{') < 0) {
            return new CompiledParts(
                    new Part[]{new LiteralPart(raw)}, EMPTY_TOKENS, false, hasSprite, dynamicSprite, false, null, raw
            );
        }
        List<Part> out = new ArrayList<>(4);
        List<CompiledToken> tokens = new ArrayList<>(2);
        boolean params = scanParts(raw, out, tokens);
        Part[] arr = out.toArray(Part[]::new);
        CompiledToken[] tokenArr = tokens.isEmpty() ? EMPTY_TOKENS : tokens.toArray(CompiledToken[]::new);
        String pure = (arr.length == 1 && arr[0] instanceof ParamPart p) ? p.key() : null;
        boolean dynamic = tokenArr.length > 0 || params;
        String synthetic = dynamic ? buildSyntheticTemplate(arr) : raw;
        return new CompiledParts(arr, tokenArr, params, hasSprite, dynamicSprite, computeRequiresViewer(tokenArr), pure, synthetic);
    }

    private static boolean hasDynamicSpriteTag(String raw, int firstIdx) {
        int idx = firstIdx;
        while (idx >= 0) {
            int argStart = idx + ITEM_SPRITE_OPEN.length();
            int close = raw.indexOf('>', argStart);
            if (close < 0) return false;
            int colon = raw.indexOf(':', argStart);
            if (colon > argStart && colon < close) {
                int nsLen = colon - argStart;
                if (nsLen != 9 || !raw.regionMatches(true, argStart, "minecraft", 0, 9)) {
                    return true;
                }
            }
            idx = raw.indexOf(ITEM_SPRITE_OPEN, close + 1);
        }
        return false;
    }

    private static Tag resolveItemSpriteTag(ArgumentQueue args, Context ctx) {
        if (!args.hasNext()) return Tag.inserting(Component.empty());
        String first = args.pop().value();
        String id;
        if (!args.hasNext()) {
            id = first;
        } else {
            StringBuilder sb = new StringBuilder(first.length() + 16);
            sb.append(first);
            while (args.hasNext()) sb.append(':').append(args.pop().value());
            id = sb.toString();
        }
        ItemSpriteLookup lookup = AetherServiceHub.find(ItemSpriteLookup.class);
        Component resolved = lookup != null ? lookup.resolveItemSprite(id) : null;
        if (resolved == null) resolved = VanillaSpriteTable.resolveComponentById(id);
        return Tag.inserting(resolved != null ? resolved : Component.empty());
    }

    private static boolean scanParts(String raw, List<Part> out, List<CompiledToken> tokens) {
        boolean params = false;
        int len = raw.length();
        int cursor = 0;
        int i = 0;
        while (i < len) {
            char ch = raw.charAt(i);
            int end = ch == '%' ? scanPapi(raw, i, len, out, tokens, cursor)
                    : (ch == '{' ? scanParam(raw, i, len, out, cursor) : -1);
            if (end > i) {
                if (ch == '{') params = true;
                cursor = end;
                i = end;
                continue;
            }
            i++;
        }
        if (cursor < len) out.add(new LiteralPart(raw.substring(cursor)));
        return params;
    }

    private static int scanPapi(
            String raw, int open, int len, List<Part> out, List<CompiledToken> tokens, int cursor
    ) {
        int close = CompiledPlaceholderTemplate.findClosingPercent(raw, open + 1, len);
        if (close < 0) return -1;
        CompiledToken tok = CompiledPlaceholderTemplate.parseToken(
                raw.substring(open + 1, close), raw.substring(open, close + 1)
        );
        if (tok == null) return -1;
        if (open > cursor) out.add(new LiteralPart(raw.substring(cursor, open)));
        out.add(new PapiPart(tok));
        tokens.add(tok);
        return close + 1;
    }

    private static int scanParam(String raw, int open, int len, List<Part> out, int cursor) {
        int close = findCloseParam(raw, open + 1, len);
        if (close < 0) return -1;
        String body = raw.substring(open + 1, close);
        int defIdx = body.indexOf(":-");
        String key = defIdx > 0 ? body.substring(0, defIdx) : body;
        if (!isValidParamKey(key)) return -1;
        String defVal = defIdx > 0 ? body.substring(defIdx + 2) : null;
        if (open > cursor) out.add(new LiteralPart(raw.substring(cursor, open)));
        out.add(new ParamPart(key, defVal));
        return close + 1;
    }

    private static int findCloseParam(String s, int from, int len) {
        for (int j = from; j < len; j++) {
            char c = s.charAt(j);
            if (c == '}') return j;
            if (c == '{' || c == '\n' || c == '\r') return -1;
        }
        return -1;
    }

    private static boolean isValidParamKey(String key) {
        int dot = key.indexOf('.');
        if (dot <= 0 || dot >= key.length() - 1) return false;
        for (int i = 0, n = key.length(); i < n; i++) {
            char c = key.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '_' && c != '-' && c != '.' && c != '@') return false;
        }
        return true;
    }

    private static boolean computeRequiresViewer(CompiledToken[] tokens) {
        for (CompiledToken token : tokens) {
            if (token.requiresViewer()) return true;
        }
        return false;
    }

    private static String buildSyntheticTemplate(Part[] parts) {
        StringBuilder sb = new StringBuilder();
        int idx = 0;
        for (Part part : parts) {
            if (part instanceof LiteralPart lit) sb.append(lit.text());
            else sb.append('<').append(SYNTHETIC_TAG_PREFIX).append(idx++).append('>');
        }
        return sb.toString();
    }
}
