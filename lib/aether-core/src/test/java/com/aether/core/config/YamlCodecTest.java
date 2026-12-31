package com.aether.core.config;

import com.aether.core.registry.AetherRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class YamlCodecTest {
    @Test
    void bundledDefaultsMustBePresentAndPassTheSameFieldValidation() {
        var number = YamlCodec.intRange(1, 4);
        var limits = YamlLoader.parseString("slots: 3\nrows: -1");
        assertEquals(3, number.optionalFrom("slots", limits).defaultValue());
        assertThrows(IllegalArgumentException.class, () -> number.optionalFrom("rows", limits));
        assertThrows(IllegalArgumentException.class, () -> number.optionalFrom("missing", limits));
    }


    private enum Mode { FAST_TRACK, BALANCED, SAFE }

    private record EntryCfg(String name, int level, boolean active, Mode mode) {}

    private record TreeNode(String label, List<TreeNode> children) {}

    private sealed interface Shape permits Circle, Box {}
    private record Circle(double radius) implements Shape {}
    private record Box(double width, double height) implements Shape {}

    @Test
    void yamlNodePreservesSpansAndPathsAcrossNestedStructures() {
        YamlSection sec = YamlLoader.parseString("nested.yml", """
                title: "demo"
                items:
                  - label: first
                    tags: [a, b]
                  - label: second
                """, YamlLoadOptions.DEFAULT, null);
        YamlNode.Mapping root = sec.asNode();
        assertEquals("nested.yml", root.span().source());

        YamlNode.Scalar title = assertInstanceOf(YamlNode.Scalar.class, root.child("title"));
        assertEquals("demo", title.asString());
        assertEquals("title", title.path());
        assertEquals(1, title.span().line());

        YamlNode.Seq items = assertInstanceOf(YamlNode.Seq.class, root.child("items"));
        assertEquals(2, items.size());
        YamlNode.Mapping first = assertInstanceOf(YamlNode.Mapping.class, items.get(0));
        assertEquals("items[0]", first.path());
        YamlNode.Scalar firstLabel = assertInstanceOf(YamlNode.Scalar.class, first.child("label"));
        assertEquals("first", firstLabel.asString());
        assertEquals(3, firstLabel.span().line());

        YamlNode.Seq tags = assertInstanceOf(YamlNode.Seq.class, first.child("tags"));
        assertEquals("b", assertInstanceOf(YamlNode.Scalar.class, tags.get(1)).asString());
        assertEquals("items[0].tags[1]", tags.get(1).path());
    }

    @Test
    void recordCodecValidatesRangesEnumsDefaultsAndUnknownKeyTypos() {
        YamlCodec<EntryCfg> codec = YamlCodec.record(
                YamlCodec.NON_BLANK_STRING.required("name"),
                YamlCodec.intRange(1, 100).optional("level", 10),
                YamlCodec.BOOL.optional("active", true),
                YamlCodec.enumOf(Mode.class).optional("mode", Mode.BALANCED),
                EntryCfg::new
        );

        ConfigDiagnostics okDiag = new ConfigDiagnostics();
        EntryCfg ok = codec.decode(YamlLoader.parseString("""
                name: fox
                level: 42
                active: false
                mode: fast-track
                """), okDiag);
        assertFalse(okDiag.hasErrors());
        assertEquals(0, okDiag.warningCount());
        assertEquals(new EntryCfg("fox", 42, false, Mode.FAST_TRACK), ok);

        ConfigDiagnostics warnDiag = new ConfigDiagnostics();
        EntryCfg defaulted = codec.decode(YamlLoader.parseString("""
                name: wolf
                actve: true
                """), warnDiag);
        assertFalse(warnDiag.hasErrors());
        assertEquals(1, warnDiag.warningCount());
        assertTrue(warnDiag.entries().getFirst().message().contains("active"));
        assertEquals(new EntryCfg("wolf", 10, true, Mode.BALANCED), defaulted);

        ConfigDiagnostics errDiag = new ConfigDiagnostics();
        assertNull(codec.decode(YamlLoader.parseString("""
                level: 999
                mode: fast_trak
                """), errDiag));
        assertEquals(3, errDiag.errorCount());
        assertTrue(errDiag.entries().stream().anyMatch(i -> i.message().contains("FAST_TRACK")));
    }

    @Test
    void strictRecordKeysReachBothAlternativesAndStayLocalToTheDecode() {
        var pair = YamlCodec.record(YamlCodec.INT.required("base-y"), YamlCodec.INT.optional("amount", 1), Integer::sum);
        var fields = YamlLoader.parseString("rows: [{base_y: 4}]");
        var other = YamlCodec.record(YamlCodec.INT.required("x"), YamlCodec.INT.required("z"), Integer::sum);
        for (var choice : List.of(YamlCodec.either(pair, other), YamlCodec.either(other, pair))) {
            var diag = new ConfigDiagnostics();
            var rows = YamlCodec.listOf(choice);
            assertEquals(List.of(), rows.strictRecords().decode(fields.node("rows"), diag));
            assertEquals(1, diag.errorCount());
            assertEquals("rows[0].base_y", diag.entries().getFirst().path());
            assertEquals(List.of(5), rows.decode(fields.node("rows"), diag));
            assertEquals(1, diag.errorCount());
        }
    }

    @Test
    void exactReaderValidatesDelegatedFieldsAndRejectsCaseChanges() {
        var diag = new ConfigDiagnostics();
        var fields = YamlLoader.parseString("name: demo\nrequires: []\nextra: true\nBase-Y: 3").asNode().reader(diag);
        assertEquals("demo", fields.req("name", YamlCodec.STRING));
        assertNotNull(fields.node("requires"));
        fields.allowAll(List.of("extra"));
        fields.opt("base-y", YamlCodec.INT, 0);
        fields.rejectUnknownKeys();
        assertEquals(1, diag.errorCount());
        assertEquals("Base-Y", diag.entries().getFirst().path());
        assertThrows(IllegalStateException.class, fields::rejectUnknownKeys);
    }

    @Test
    void collectionsEitherAndLazyRecursiveCodecsWork() {
        YamlCodec<Map<Character, Integer>> charCodec = YamlCodec.charMapOf(YamlCodec.INT);
        ConfigDiagnostics charDiag = new ConfigDiagnostics();
        Map<Character, Integer> chars = charCodec.decode(YamlLoader.parseString("A: 1\nBC: 2\n"), charDiag);
        assertNotNull(chars);
        assertEquals(1, chars.get('A'));
        assertEquals(1, charDiag.errorCount());

        YamlCodec<Map<Mode, String>> enumMapCodec = YamlCodec.enumKeyMapOf(Mode.class, YamlCodec.STRING);
        ConfigDiagnostics emDiag = new ConfigDiagnostics();
        Map<Mode, String> em = enumMapCodec.decode(YamlLoader.parseString("fast-track: go\nsafe: stop\n"), emDiag);
        assertFalse(emDiag.hasErrors());
        assertEquals(Map.of(Mode.FAST_TRACK, "go", Mode.SAFE, "stop"), em);

        YamlCodec<List<String>> scalarOrList = YamlCodec.either(
                node -> node instanceof YamlNode.Scalar,
                YamlCodec.STRING.map(List::of),
                YamlCodec.STRING_LIST
        );
        ConfigDiagnostics eitherDiag = new ConfigDiagnostics();
        assertEquals(List.of("solo"), scalarOrList.decode(YamlLoader.parseString("v: solo").node("v"), eitherDiag));
        assertEquals(List.of("x", "y"), scalarOrList.decode(YamlLoader.parseString("v: [x, y]").node("v"), eitherDiag));
        assertFalse(eitherDiag.hasErrors());

        AtomicReference<YamlCodec<TreeNode>> holder = new AtomicReference<>();
        YamlCodec<TreeNode> lazyNode = YamlCodec.lazy(holder::get);
        holder.set(YamlCodec.record(
                YamlCodec.NON_BLANK_STRING.required("label"),
                YamlCodec.listOf(lazyNode).optional("children", List.of()),
                TreeNode::new
        ));
        ConfigDiagnostics treeDiag = new ConfigDiagnostics();
        TreeNode root = holder.get().decode(YamlLoader.parseString("""
                label: root
                children:
                  - label: child1
                  - label: child2
                    children:
                      - label: leaf
                """), treeDiag);
        assertFalse(treeDiag.hasErrors());
        assertNotNull(root);
        assertEquals("leaf", root.children().get(1).children().getFirst().label());
    }

    @Test
    void dispatchCodecIntegratesWithAetherRegistryAliasesPriorityAndHints() {
        AetherRegistry<YamlCodec<? extends Shape>> reg = AetherRegistry.create("shapes");
        YamlCodec<Circle> circleCodec = YamlCodec.record(
                YamlCodec.doubleRange(0.1, 1000.0).required("radius"),
                YamlCodec.BOOL.optional("filled", true),
                (r, ignored) -> new Circle(r)
        );
        YamlCodec<Circle> doubledCircle = YamlCodec.record(
                YamlCodec.doubleRange(0.1, 1000.0).required("radius"),
                YamlCodec.BOOL.optional("filled", true),
                (r, ignored) -> new Circle(r * 2.0)
        );
        YamlCodec<Box> boxCodec = YamlCodec.record(
                YamlCodec.DOUBLE.required("width"),
                YamlCodec.DOUBLE.required("height"),
                Box::new
        );
        reg.register("circle", circleCodec, "core", AetherRegistry.DEFAULT_PRIORITY, List.of("round"));
        reg.register("box", boxCodec, "core", AetherRegistry.DEFAULT_PRIORITY, List.of("rect"));

        YamlCodec<Shape> shapeCodec = YamlCodec.dispatch("type", reg, "circle");

        ConfigDiagnostics d1 = new ConfigDiagnostics();
        Shape s1 = shapeCodec.decode(YamlLoader.parseString("type: round\nradius: 5\n"), d1);
        assertFalse(d1.hasErrors());
        assertEquals(0, d1.warningCount());
        assertEquals(new Circle(5.0), s1);

        ConfigDiagnostics dDefault = new ConfigDiagnostics();
        assertEquals(new Circle(3.0), shapeCodec.decode(YamlLoader.parseString("radius: 3\n"), dDefault));
        assertFalse(dDefault.hasErrors());

        var overrideReg = reg.register("circle", doubledCircle, "addon", AetherRegistry.DEFAULT_PRIORITY + 10, List.of());
        ConfigDiagnostics dOverride = new ConfigDiagnostics();
        assertEquals(new Circle(10.0), shapeCodec.decode(YamlLoader.parseString("type: circle\nradius: 5\n"), dOverride));
        overrideReg.close();

        ConfigDiagnostics dTypo = new ConfigDiagnostics();
        assertNull(shapeCodec.decode(YamlLoader.parseString("type: circl\nradius: 5\n"), dTypo));
        assertEquals(1, dTypo.errorCount());
        assertTrue(dTypo.entries().getFirst().message().contains("circle"));
    }

    private record AdaptiveCfg(int maxLength, boolean hideTooltip, Mode mode) {}

    @Test
    void adaptiveKeysEnumsDispatchConflictsAndSpanPreservingOverlayWork() {
        YamlCodec<AdaptiveCfg> cfgCodec = YamlCodec.record(
                YamlCodec.intRange(1, 200).optional("max-length", 32),
                YamlCodec.BOOL.optional("hide-tooltip", false),
                YamlCodec.enumOf(Mode.class).optional("mode", Mode.BALANCED),
                AdaptiveCfg::new
        );

        ConfigDiagnostics okDiag = new ConfigDiagnostics();
        AdaptiveCfg decoded = cfgCodec.decode(YamlLoader.parseString("""
                max_length: 64
                hidetooltip: true
                mode: fasttrack
                """), okDiag);
        assertFalse(okDiag.hasErrors(), okDiag::formatReport);
        assertEquals(0, okDiag.warningCount());
        assertEquals(new AdaptiveCfg(64, true, Mode.FAST_TRACK), decoded);

        ConfigDiagnostics conflictDiag = new ConfigDiagnostics();
        assertNull(cfgCodec.decode(YamlLoader.parseString("""
                max-length: 32
                max_length: 64
                """), conflictDiag));
        assertTrue(conflictDiag.hasErrors());
        assertTrue(conflictDiag.entries().stream().anyMatch(e -> e.message().contains("Duplicate")));

        YamlCodec<Map<Mode, String>> enumMapCodec = YamlCodec.enumKeyMapOf(Mode.class, YamlCodec.STRING);
        ConfigDiagnostics emDiag = new ConfigDiagnostics();
        Map<Mode, String> em = enumMapCodec.decode(YamlLoader.parseString("FastTrack: a\nSAFE: b\n"), emDiag);
        assertFalse(emDiag.hasErrors(), emDiag::formatReport);
        assertEquals(Map.of(Mode.FAST_TRACK, "a", Mode.SAFE, "b"), em);

        AetherRegistry<YamlCodec<? extends Shape>> reg = AetherRegistry.create("adaptive-shapes");
        reg.register("fast_box", YamlCodec.record(
                YamlCodec.DOUBLE.required("width"),
                YamlCodec.DOUBLE.required("height"),
                Box::new
        ), "core", AetherRegistry.DEFAULT_PRIORITY, List.of());
        reg.register("fast-box", YamlCodec.record(
                YamlCodec.DOUBLE.required("width"),
                YamlCodec.DOUBLE.required("height"),
                (w, h) -> new Box(w * 10.0, h * 10.0)
        ), "addon", AetherRegistry.DEFAULT_PRIORITY + 10, List.of());
        YamlCodec<Shape> dispatch = YamlCodec.dispatch("type", reg, null);
        assertEquals(new Box(30.0, 40.0), dispatch.decodeOrThrow(YamlLoader.parseString("TYPE: Fast Box\nwidth: 3\nheight: 4\n").asNode()));

        YamlNode.Mapping base = YamlLoader.parseString("base.yml", """
                material: grass_block
                name: "<gray>Default"
                nested:
                  keep-me: 10
                  override-me: 20
                """, YamlLoadOptions.DEFAULT, null).asNode();
        YamlNode.Mapping override = YamlLoader.parseString("override.yml", """
                material: beacon
                nested:
                  override_me: 99
                  added: true
                """, YamlLoadOptions.DEFAULT, null).asNode();
        YamlNode.Mapping merged = base.overlay(override);
        assertEquals("beacon", assertInstanceOf(YamlNode.Scalar.class, merged.childAdaptive("material")).asString());
        assertEquals(1, merged.childAdaptive("material").span().line());
        assertEquals("<gray>Default", assertInstanceOf(YamlNode.Scalar.class, merged.childAdaptive("name")).asString());
        assertEquals(2, merged.childAdaptive("name").span().line());
        YamlNode.Mapping nested = assertInstanceOf(YamlNode.Mapping.class, merged.childAdaptive("nested"));
        assertEquals(10, assertInstanceOf(YamlNode.Scalar.class, nested.childAdaptive("keep-me")).value());
        assertEquals(4, nested.childAdaptive("keep-me").span().line());
        assertEquals(99, assertInstanceOf(YamlNode.Scalar.class, nested.childAdaptive("override-me")).value());
        assertEquals(3, nested.childAdaptive("override-me").span().line());
        assertEquals(true, assertInstanceOf(YamlNode.Scalar.class, nested.childAdaptive("added")).value());

        // YAML 1.2 boolean safety: unquoted yes/no/on/off remain literal strings in keys and values
        YamlSection yn = YamlLoader.parseString("""
                yes: on
                no: off
                flag: true
                """);
        assertEquals("on", yn.string("yes", ""));
        assertEquals("off", yn.string("no", ""));
        assertEquals(Boolean.TRUE, YamlCodec.BOOL.decode(yn.node("flag"), new ConfigDiagnostics()));
    }

    @Test
    void fieldReaderTracksKeysDetectsDuplicatesSuggestsTyposAndExposesUnconsumedEntries() {
        YamlCodec<String> customCodec = YamlCodec.mapping("Expected custom mapping", r -> {
            String title = r.req("title", YamlCodec.NON_BLANK_STRING);
            int width = r.opt("button-width", YamlCodec.intRange(1, 500), 150);
            boolean hasExtras = r.has("extra-items");
            r.warnUnknownKeys(); // idempotent: read() auto-check must not duplicate warnings
            return title == null || r.hasErrors() ? null : title + ":" + width + ":" + hasExtras;
        });

        ConfigDiagnostics okDiag = new ConfigDiagnostics();
        assertEquals("Shop:200:true", customCodec.decode(YamlLoader.parseString("""
                title: Shop
                button_width: 200
                extraItems: yes
                """), okDiag));
        assertFalse(okDiag.hasErrors(), okDiag::formatReport);
        assertEquals(0, okDiag.warningCount(), okDiag::formatReport);

        // Typo on absent key still suggests canonical key name, and warning is emitted only once
        ConfigDiagnostics typoDiag = new ConfigDiagnostics();
        assertEquals("Shop:150:false", customCodec.decode(YamlLoader.parseString("""
                title: Shop
                buton-width: 180
                """), typoDiag));
        assertFalse(typoDiag.hasErrors(), typoDiag::formatReport);
        assertEquals(1, typoDiag.warningCount(), typoDiag::formatReport);
        assertTrue(typoDiag.warnings().getFirst().message().contains("button-width"));

        // Duplicate adaptive keys fail via r.hasErrors()
        ConfigDiagnostics dupDiag = new ConfigDiagnostics();
        assertNull(customCodec.decode(YamlLoader.parseString("""
                title: Shop
                button-width: 100
                button_width: 200
                """), dupDiag));
        assertTrue(dupDiag.hasErrors());
        assertTrue(dupDiag.errors().stream().anyMatch(e -> e.message().contains("Duplicate key")));

        // Non-mapping node emits custom expected message
        ConfigDiagnostics badTypeDiag = new ConfigDiagnostics();
        assertNull(customCodec.decode(YamlLoader.parseString("v: 42").node("v"), badTypeDiag));
        assertTrue(badTypeDiag.errors().getFirst().message().contains("Expected custom mapping"));

        // Open-schema unconsumedEntries() returns only keys not queried or allowed
        YamlNode.Mapping openMap = YamlLoader.parseString("""
                material: STONE
                slot-id: 3
                max-stack-size: 16
                rarity: EPIC
                """).asNode();
        ConfigDiagnostics openDiag = new ConfigDiagnostics();
        YamlFieldReader openReader = openMap.reader(openDiag);
        openReader.allow("slot_id");
        assertEquals("STONE", openReader.opt("material", YamlCodec.STRING, ""));
        assertEquals(List.of("max-stack-size", "rarity"), List.copyOf(openReader.unconsumedEntries().keySet()));
        assertFalse(openDiag.hasErrors());
        assertFalse(openDiag.hasWarnings());
    }

    @Test
    void derivedSectionsKeepTypesSourceAndLiteralTextInSnapshots() {
        var raw = YamlLoader.parseString("rows: [{id: alpha, value: {ref: param.limit}, enabled: {ref: param.on}}]");
        var bound = raw.bindScalars("ref", Map.of("param.limit", 16, "param.on", true), s -> s.replace("alpha", "beta"));
        var item = bound.sectionList("rows").getFirst();
        assertEquals(16, item.rawValue("value"));
        assertEquals(true, item.rawValue("enabled"));
        assertEquals("beta", item.string("id", ""));
        assertEquals("alpha", raw.sectionList("rows").getFirst().string("id", ""));
        assertEquals(raw.sourceName(), item.sourceName());
        assertEquals(bound.rawMap(), YamlLoader.parseString(YamlSync.snapshot(bound)).rawMap());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> raw.bindScalars("ref", Map.of(), s -> s));
    }

    @Test
    void derivedDataOwnsNestedValuesAndRejectsMalformedReferences() {
        var list = new java.util.ArrayList<>(List.of(2));
        var section = YamlSection.EMPTY.withEntries(Map.of("outer", Map.of("items", list)));
        list.add(3);
        assertEquals(List.of(2), section.rawValue("outer.items"));
        var alternate = YamlLoader.parseString("field: {from: alpha}");
        assertEquals(4, alternate.bindScalars("from", Map.of("alpha", 4), v -> v).intValue("field", 0));
        for (String bad : List.of("{ref: 4}", "{ref: alpha, x: 4}", "{ref: missing}")) {
            var root = YamlLoader.parseString("outer: {items: [" + bad + "]}");
            var failure = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> root.bindScalars("ref", Map.of("alpha", 4), v -> v));
            assertTrue(failure.getMessage().contains("outer.items[0]"));
        }
        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class, () -> section.withEntries(null));
        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class, () -> section.withValue(null, 1));
        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class, () -> section.withValue("outer", null));
        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class, () -> YamlSync.snapshot(null));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> section.withValue("outer", new Object()));
        var mutable = new java.util.ArrayList<>(List.of("a"));
        var copied = section.withValue("outer", mutable);
        mutable.add("b");
        assertEquals(List.of("a"), copied.rawValue("outer"));
    }
}
