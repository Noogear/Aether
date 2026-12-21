package com.aether.core.config;

import com.aether.core.registry.TypeRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class YamlCodecTest {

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
    void dispatchCodecIntegratesWithTypeRegistryAliasesPriorityAndHints() {
        TypeRegistry<YamlCodec<? extends Shape>> reg = new TypeRegistry<>();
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
        reg.register("circle", circleCodec, "core", TypeRegistry.DEFAULT_PRIORITY, List.of("round"));
        reg.register("box", boxCodec, "core", TypeRegistry.DEFAULT_PRIORITY, List.of("rect"));

        YamlCodec<Shape> shapeCodec = YamlCodec.dispatch("type", reg, "circle");

        ConfigDiagnostics d1 = new ConfigDiagnostics();
        Shape s1 = shapeCodec.decode(YamlLoader.parseString("type: round\nradius: 5\n"), d1);
        assertFalse(d1.hasErrors());
        assertEquals(0, d1.warningCount());
        assertEquals(new Circle(5.0), s1);

        ConfigDiagnostics dDefault = new ConfigDiagnostics();
        assertEquals(new Circle(3.0), shapeCodec.decode(YamlLoader.parseString("radius: 3\n"), dDefault));
        assertFalse(dDefault.hasErrors());

        var overrideReg = reg.register("circle", doubledCircle, "addon", TypeRegistry.DEFAULT_PRIORITY + 10, List.of());
        ConfigDiagnostics dOverride = new ConfigDiagnostics();
        assertEquals(new Circle(10.0), shapeCodec.decode(YamlLoader.parseString("type: circle\nradius: 5\n"), dOverride));
        overrideReg.close();

        ConfigDiagnostics dTypo = new ConfigDiagnostics();
        assertNull(shapeCodec.decode(YamlLoader.parseString("type: circl\nradius: 5\n"), dTypo));
        assertEquals(1, dTypo.errorCount());
        assertTrue(dTypo.entries().getFirst().message().contains("circle"));
    }
}
