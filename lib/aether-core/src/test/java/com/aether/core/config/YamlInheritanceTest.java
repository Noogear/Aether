package com.aether.core.config;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link YamlInheritance} structural-sharing deep merges, single/multi-parent inheritance,
 * {@code abstract} template exclusion, cycle detection, typo suggestions, and {@link SourceSpan} retention.
 */
final class YamlInheritanceTest {

    @Test
    void deepMergeSharesUnmodifiedSubtreesAndRecursivelyMergesNestedMaps() {
        YamlSection base = YamlLoader.parseString("base.yml", """
                duration: 40
                motion:
                  height: 1.2
                  easing: smoothstep
                unchanged:
                  key: keep
                tags: [a, b]
                """, YamlLoadOptions.DEFAULT, null);
        YamlSection overlay = YamlLoader.parseString("child.yml", """
                motion:
                  height: 2.5
                tags: [c]
                extra: true
                """, YamlLoadOptions.DEFAULT, null);

        YamlSection merged = YamlInheritance.deepMerge(base, overlay);
        assertEquals(40, merged.intValue("duration", 0));
        assertEquals(2.5D, merged.doubleValue("motion.height", 0.0D), 1e-6D);
        assertEquals("smoothstep", merged.string("motion.easing", ""));
        assertEquals(List.of("c"), merged.stringList("tags"));
        assertTrue(merged.boolValue("extra", false));
        // Unmodified nested map is structurally shared rather than copied
        assertSame(base.rawValue("unchanged"), merged.rawValue("unchanged"));
        assertEquals("child.yml", merged.sourceName());
    }

    @Test
    void resolveHandlesSingleAndMultiParentInheritanceAbstractExclusionAndDirectiveStripping() {
        Map<String, YamlSection> raw = new LinkedHashMap<>();
        raw.put("base_anim", YamlLoader.parseString("actions.yml", """
                abstract: true
                priority: 2
                motion:
                  speed: 1.0
                  height: 0.5
                sound: entity.wolf.ambient
                """, YamlLoadOptions.DEFAULT, null));
        raw.put("jump_mixin", YamlLoader.parseString("actions.yml", """
                abstract: true
                motion:
                  height: 1.8
                particle: heart
                """, YamlLoadOptions.DEFAULT, null));
        raw.put("happy_jump", YamlLoader.parseString("custom.yml", """
                extends: [base_anim, jump_mixin]
                motion:
                  speed: 2.0
                cooldown: 60
                """, YamlLoadOptions.DEFAULT, null));
        raw.put("celebrate_jump", YamlLoader.parseString("custom.yml", """
                extends: happy_jump
                priority: 4
                """, YamlLoadOptions.DEFAULT, null));

        ConfigDiagnostics diag = new ConfigDiagnostics();
        Map<String, YamlSection> resolved = YamlInheritance.resolve(raw, diag);

        assertFalse(diag.hasErrors(), diag::formatReport);
        assertEquals(2, resolved.size());
        assertNull(resolved.get("base_anim"));
        assertNull(resolved.get("jump_mixin"));

        YamlSection happy = resolved.get("happy_jump");
        assertNotNull(happy);
        assertFalse(happy.contains("extends"));
        assertFalse(happy.contains("abstract"));
        assertEquals(2, happy.intValue("priority", 0));
        assertEquals(2.0D, happy.doubleValue("motion.speed", 0.0D), 1e-6D);
        assertEquals(1.8D, happy.doubleValue("motion.height", 0.0D), 1e-6D);
        assertEquals("heart", happy.string("particle", ""));
        assertEquals("entity.wolf.ambient", happy.string("sound", ""));
        assertEquals(60, happy.intValue("cooldown", 0));

        YamlSection celebrate = resolved.get("celebrate_jump");
        assertNotNull(celebrate);
        assertEquals(4, celebrate.intValue("priority", 0));
        assertEquals(1.8D, celebrate.doubleValue("motion.height", 0.0D), 1e-6D);
        assertEquals(60, celebrate.intValue("cooldown", 0));
        assertEquals("custom.yml", celebrate.sourceName());
        assertTrue(celebrate.spanOf("priority").line() > 0);
    }

    @Test
    void resolveDetectsCyclesMissingParentsWithTypoHintsInvalidTypesAndNullDiagnosticsFailFast() {
        Map<String, YamlSection> raw = new LinkedHashMap<>();
        raw.put("celebrate", YamlLoader.parseString("a.yml", "duration: 20\n", YamlLoadOptions.DEFAULT, null));
        raw.put("cycle_a", YamlLoader.parseString("cycle.yml", "extends: cycle_b\n", YamlLoadOptions.DEFAULT, null));
        raw.put("cycle_b", YamlLoader.parseString("cycle.yml", "extends: cycle_a\n", YamlLoadOptions.DEFAULT, null));
        raw.put("typo_child", YamlLoader.parseString("typo.yml", "extends: celebrat\n", YamlLoadOptions.DEFAULT, null));
        raw.put("bad_type", YamlLoader.parseString("bad.yml", "extends: 12345\n", YamlLoadOptions.DEFAULT, null));

        ConfigDiagnostics diag = new ConfigDiagnostics();
        Map<String, YamlSection> resolved = YamlInheritance.resolve(raw, diag);

        // Valid entry still succeeds while broken entries are isolated and reported
        assertEquals(1, resolved.size());
        assertNotNull(resolved.get("celebrate"));
        assertTrue(diag.hasErrors());
        String report = diag.formatReport();
        assertTrue(report.contains("Circular template inheritance"), report);
        assertTrue(report.contains("cycle_a -> cycle_b -> cycle_a"), report);
        assertTrue(report.contains("Missing parent template 'celebrat'"), report);
        assertTrue(report.contains("Did you mean 'celebrate'?"), report);
        assertTrue(report.contains("Expected non-blank parent template ID"), report);

        // Passing null diagnostics fails fast with ValidationException
        assertThrows(ConfigDiagnostics.ValidationException.class, () -> YamlInheritance.resolve(raw, null));
    }
}
