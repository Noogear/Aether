package com.aether.codegen;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.StringEntry;
import java.lang.classfile.instruction.ConstantInstruction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.TreeSet;

/** Generates the headless effect index from the pinned API without initializing Bukkit. */
public final class PaperKeys {
    private PaperKeys() {}

    public static void main(String[] args) throws IOException {
        var keys = new TreeSet<String>();
        try (var in = Objects.requireNonNull(PaperKeys.class.getResourceAsStream(
                "/io/papermc/paper/registry/keys/MobEffectKeys.class"))) {
            var type = ClassFile.of().parse(in.readAllBytes());
            var init = type.methods().stream().filter(m -> m.methodName().equalsString("<clinit>"))
                    .findFirst().orElseThrow().code().orElseThrow();
            for (var item : init) {
                if (item instanceof ConstantInstruction.LoadConstantInstruction op && op.constantEntry() instanceof StringEntry name) {
                    String key = name.stringValue();
                    if (!key.matches("[a-z0-9_./-]+") || !keys.add(key)) {
                        throw new IllegalStateException("Invalid or duplicate Paper mob effect key " + key);
                    }
                }
            }
            if (keys.isEmpty() || keys.size() != type.fields().size()) {
                throw new IllegalStateException("Paper MobEffectKeys changed format. Verify the generated keys.");
            }
        }
        Path file = Path.of(args[0], "com/aether/engine/fx/BuiltinEffects.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                package com.aether.engine.fx;

                final class BuiltinEffects {
                    static final java.util.Set<String> KEYS = java.util.Set.of("%s");
                    private BuiltinEffects() {}
                }
                """.formatted(String.join("\", \"", keys)));
    }
}
