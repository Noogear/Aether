package com.aether.core.arch;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.classfile.AccessFlags;
import java.lang.classfile.Annotation;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.ExceptionsAttribute;
import java.lang.classfile.attribute.RecordAttribute;
import java.lang.classfile.attribute.RecordComponentInfo;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeInvisibleParameterAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeVisibleParameterAnnotationsAttribute;
import java.lang.classfile.attribute.SignatureAttribute;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Zero-dependency Java 25 native bytecode architecture verifier built on {@code java.lang.classfile} (JEP 484).
 * Verifies package cycles, forbidden dependencies, forbidden method calls, CLASS-retained annotations,
 * and strict zero-NMS public API signatures (preventing internal native types from leaking outward).
 */
public final class BytecodeArchGuard {

    private static final Pattern GENERIC_CLASS_REF = Pattern.compile("L([A-Za-z0-9_/$]+)(?:<|;)");

    public record AnalyzedClass(
            String className,
            String packageName,
            boolean isPublic,
            String superClassName,
            Set<String> interfaces,
            Set<String> referencedClasses,
            Set<String> publicApiTypes,
            Set<String> invokedMethods,
            Set<String> annotations,
            Set<String> mutableStaticFields
    ) {}

    private final List<AnalyzedClass> classes;

    private BytecodeArchGuard(List<AnalyzedClass> classes) {
        this.classes = classes;
    }

    public static BytecodeArchGuard scanMainClassesOf(Class<?> anchorClass) {
        return scanLocation(resolveClassesDirectory(anchorClass));
    }

    public static BytecodeArchGuard scanLocation(Path location) {
        if (Files.isDirectory(location)) {
            return scanDirectory(location);
        }
        if (Files.isRegularFile(location) && location.toString().endsWith(".jar")) {
            return scanJar(location);
        }
        fail("BytecodeArchGuard target location is neither a directory nor a .jar file: " + location);
        throw new AssertionError("unreachable");
    }

    public static BytecodeArchGuard scanDirectory(Path classesDir) {
        List<AnalyzedClass> parsed = new ArrayList<>();
        ClassFile cf = ClassFile.of();
        try (Stream<Path> walk = Files.walk(classesDir)) {
            List<Path> classFiles = walk
                    .filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".class"))
                    .toList();
            for (Path file : classFiles) {
                parsed.add(analyzeClass(cf.parse(file)));
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed scanning bytecode in " + classesDir, ex);
        }
        if (parsed.isEmpty()) {
            fail("BytecodeArchGuard found 0 compiled .class files in " + classesDir);
        }
        return new BytecodeArchGuard(List.copyOf(parsed));
    }

    public static BytecodeArchGuard scanJar(Path jarPath) {
        List<AnalyzedClass> parsed = new ArrayList<>();
        ClassFile cf = ClassFile.of();
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().endsWith(".class")) continue;
                try (var in = jar.getInputStream(entry)) {
                    parsed.add(analyzeClass(cf.parse(in.readAllBytes())));
                }
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed scanning jar bytecode in " + jarPath, ex);
        }
        if (parsed.isEmpty()) {
            fail("BytecodeArchGuard found 0 compiled .class files in " + jarPath);
        }
        return new BytecodeArchGuard(List.copyOf(parsed));
    }

    public int classCount() {
        return classes.size();
    }

    public void assertNoPackageCycles(String basePackage) {
        String prefix = basePackage + ".";
        Map<String, Set<String>> edges = new LinkedHashMap<>();
        for (AnalyzedClass cls : classes) {
            String srcSlice = sliceOf(cls.packageName(), prefix);
            if (srcSlice == null) continue;
            Set<String> targets = edges.computeIfAbsent(srcSlice, ignored -> new HashSet<>());
            for (String ref : cls.referencedClasses()) {
                String dstSlice = sliceOf(packageOf(ref), prefix);
                if (dstSlice != null && !dstSlice.equals(srcSlice)) {
                    targets.add(dstSlice);
                }
            }
        }
        List<String> cycles = detectCycles(edges);
        if (!cycles.isEmpty()) {
            fail("Bytecode package cycle(s) under " + basePackage + ":\n  " + String.join("\n  ", cycles));
        }
    }

    /**
     * Ensures no public class/method/field signature exposes forbidden internal types
     * (e.g., {@code net.minecraft.}, {@code org.bukkit.craftbukkit.}, {@code ca.spottedleaf.moonrise.}).
     */
    public void assertPublicApiNeverExposes(List<String> forbiddenPrefixes) {
        assertPublicApiNeverExposesExcept(List.of(), forbiddenPrefixes);
    }

    /**
     * Same as {@link #assertPublicApiNeverExposes}, while allowing a designated module-internal package
     * (e.g. {@code com.aether.engine.internal}) that is separately forbidden from all external modules.
     */
    public void assertPublicApiNeverExposesExcept(@org.jspecify.annotations.Nullable String allowedInternalPkg, List<String> forbiddenPrefixes) {
        assertPublicApiNeverExposesExcept(allowedInternalPkg == null ? List.of() : List.of(allowedInternalPkg), forbiddenPrefixes);
    }

    /**
     * Same as {@link #assertPublicApiNeverExposes}, while allowing designated module-internal packages
     * that are separately forbidden from all external modules.
     */
    public void assertPublicApiNeverExposesExcept(Collection<String> allowedInternalPkgs, List<String> forbiddenPrefixes) {
        List<String> violations = new ArrayList<>();
        for (AnalyzedClass cls : classes) {
            if (!cls.isPublic() || isAllowedInternal(cls.packageName(), allowedInternalPkgs)) continue;
            for (String exposed : cls.publicApiTypes()) {
                for (String forbidden : forbiddenPrefixes) {
                    if (exposed.startsWith(forbidden)) {
                        violations.add(cls.className() + " exposes " + exposed);
                    }
                }
            }
        }
        if (!violations.isEmpty()) {
            fail("Public API signature leaks forbidden internal type(s):\n  " + String.join("\n  ", violations));
        }
    }

    private static boolean isAllowedInternal(String packageName, Collection<String> allowedPkgs) {
        for (String allowed : allowedPkgs) {
            if (packageName.equals(allowed) || packageName.startsWith(allowed + ".")) return true;
        }
        return false;
    }

    public void assertNoDependencyOn(List<String> forbiddenPrefixes) {
        assertNoDependencyOn(null, forbiddenPrefixes);
    }

    public void assertNoDependencyOn(String onlyPackagePrefix, List<String> forbiddenPrefixes) {
        List<String> violations = new ArrayList<>();
        for (AnalyzedClass cls : classes) {
            if (onlyPackagePrefix != null && !cls.packageName().startsWith(onlyPackagePrefix)) continue;
            for (String ref : cls.referencedClasses()) {
                for (String forbidden : forbiddenPrefixes) {
                    if (ref.startsWith(forbidden)) {
                        violations.add(cls.className() + " -> " + ref);
                    }
                }
            }
        }
        if (!violations.isEmpty()) {
            fail("Forbidden bytecode dependency violation(s):\n  " + String.join("\n  ", violations));
        }
    }

    public void assertNoMethodCall(String ownerClass, String methodName) {
        String signature = ownerClass + "#" + methodName;
        List<String> violations = new ArrayList<>();
        for (AnalyzedClass cls : classes) {
            if (cls.invokedMethods().contains(signature)) {
                violations.add(cls.className() + " calls " + signature);
            }
        }
        if (!violations.isEmpty()) {
            fail("Forbidden bytecode method invocation(s):\n  " + String.join("\n  ", violations));
        }
    }

    public void assertClassesInPackageAnnotatedWith(String packageFragment, String annotationClassName) {
        List<String> violations = new ArrayList<>();
        for (AnalyzedClass cls : classes) {
            if (cls.className().contains("$") || cls.className().endsWith(".package-info")) continue;
            if (!cls.packageName().contains(packageFragment)) continue;
            if (!cls.annotations().contains(annotationClassName)) {
                violations.add(cls.className() + " missing @" + annotationClassName);
            }
        }
        if (!violations.isEmpty()) {
            fail("Missing required annotation:\n  " + String.join("\n  ", violations));
        }
    }

    public void assertNoDirectSubclassOf(String forbiddenSuperClass) {
        List<String> violations = new ArrayList<>();
        for (AnalyzedClass cls : classes) {
            if (forbiddenSuperClass.equals(cls.superClassName())) {
                violations.add(cls.className() + " directly extends " + forbiddenSuperClass);
            }
        }
        if (!violations.isEmpty()) {
            fail("Forbidden superclass violation(s):\n  " + String.join("\n  ", violations));
        }
    }

    public void assertNoPublicListener() {
        Map<String, AnalyzedClass> byName = new HashMap<>(classes.size() * 2);
        for (AnalyzedClass cls : classes) byName.put(cls.className(), cls);
        List<String> violations = new ArrayList<>();
        for (AnalyzedClass cls : classes) {
            if (!cls.isPublic()) continue;
            if ("com.aether.engine.runtime.AetherPlugin".equals(cls.superClassName())
                    || "org.bukkit.plugin.java.JavaPlugin".equals(cls.superClassName())) {
                continue;
            }
            if (implementsListenerTransitively(cls, byName, new HashSet<>())) {
                violations.add(cls.className() + " publicly implements org.bukkit.event.Listener");
            }
        }
        if (!violations.isEmpty()) {
            fail("Public service class(es) leak Bukkit Listener API (ARCH-07):\n  " + String.join("\n  ", violations));
        }
    }

    private static boolean implementsListenerTransitively(
            AnalyzedClass cls, Map<String, AnalyzedClass> byName, Set<String> visited
    ) {
        if (!visited.add(cls.className())) return false;
        if (cls.interfaces().contains("org.bukkit.event.Listener")) return true;
        for (String iface : cls.interfaces()) {
            AnalyzedClass ifaceModel = byName.get(iface);
            if (ifaceModel != null && implementsListenerTransitively(ifaceModel, byName, visited)) return true;
        }
        AnalyzedClass superModel = byName.get(cls.superClassName());
        return superModel != null && implementsListenerTransitively(superModel, byName, visited);
    }

    public void assertNoMutableStaticFields() {
        List<String> violations = new ArrayList<>();
        for (AnalyzedClass cls : classes) {
            for (String fieldName : cls.mutableStaticFields()) {
                violations.add(cls.className() + "#" + fieldName);
            }
        }
        if (!violations.isEmpty()) {
            fail("Non-final mutable static field violation(s) (CONC-06):\n  " + String.join("\n  ", violations));
        }
    }

    public void assertAllPackagesNullMarked() {
        Set<String> packagesWithClasses = new HashSet<>();
        Set<String> nullMarkedPackages = new HashSet<>();
        for (AnalyzedClass cls : classes) {
            if (cls.className().endsWith(".package-info")) {
                if (cls.annotations().contains("org.jspecify.annotations.NullMarked")) {
                    nullMarkedPackages.add(cls.packageName());
                }
            } else if (!cls.packageName().isEmpty()) {
                packagesWithClasses.add(cls.packageName());
            }
        }
        List<String> missing = new ArrayList<>();
        for (String pkg : packagesWithClasses) {
            if (!nullMarkedPackages.contains(pkg)) {
                missing.add(pkg);
            }
        }
        if (!missing.isEmpty()) {
            missing.sort(String::compareTo);
            fail("Package(s) missing @NullMarked package-info.java (QUAL-06):\n  " + String.join("\n  ", missing));
        }
    }

    private static AnalyzedClass analyzeClass(ClassModel model) {
        String className = internalToDot(model.thisClass().asInternalName());
        String pkg = packageOf(className);
        boolean isPublic = model.flags().has(AccessFlag.PUBLIC) && !model.flags().has(AccessFlag.SYNTHETIC);
        String superName = model.superclass().map(c -> internalToDot(c.asInternalName())).orElse("");
        Set<String> ifaces = new HashSet<>();
        for (ClassEntry iface : model.interfaces()) {
            ifaces.add(internalToDot(iface.asInternalName()));
        }

        Set<String> refs = new HashSet<>();
        Set<String> calls = new HashSet<>();
        for (PoolEntry entry : model.constantPool()) {
            if (entry instanceof ClassEntry ce) {
                String name = internalToDot(ce.asInternalName());
                if (!name.startsWith("[")) refs.add(name);
            } else if (entry instanceof MemberRefEntry mre) {
                String owner = internalToDot(mre.owner().asInternalName());
                refs.add(owner);
                calls.add(owner + "#" + mre.name().stringValue());
            }
        }

        Set<String> publicApiTypes = isPublic ? collectPublicApiTypes(model, superName) : Set.of();

        Set<String> anns = new HashSet<>();
        for (var attr : model.attributes()) {
            if (attr instanceof RuntimeVisibleAnnotationsAttribute vis) {
                collectAnnotationNames(vis.annotations(), anns);
            } else if (attr instanceof RuntimeInvisibleAnnotationsAttribute invis) {
                collectAnnotationNames(invis.annotations(), anns);
            }
        }
        Set<String> mutableStatics = new HashSet<>();
        for (FieldModel field : model.fields()) {
            AccessFlags f = field.flags();
            String name = field.fieldName().stringValue();
            if (f.has(AccessFlag.STATIC) && !f.has(AccessFlag.FINAL) && !f.has(AccessFlag.SYNTHETIC)
                    && !name.startsWith("$") && !"serialVersionUID".equals(name)) {
                mutableStatics.add(name);
            }
        }
        return new AnalyzedClass(
                className, pkg, isPublic, superName, Set.copyOf(ifaces),
                Set.copyOf(refs), Set.copyOf(publicApiTypes), Set.copyOf(calls), Set.copyOf(anns),
                Set.copyOf(mutableStatics)
        );
    }

    private static Set<String> collectPublicApiTypes(ClassModel model, String superName) {
        Set<String> exposed = new HashSet<>();
        if (!superName.isEmpty()) exposed.add(superName);
        for (ClassEntry iface : model.interfaces()) {
            exposed.add(internalToDot(iface.asInternalName()));
        }
        for (var attr : model.attributes()) {
            collectPublicAttrTypes(attr, exposed);
        }
        for (FieldModel field : model.fields()) {
            if (!isExternallyVisible(field.flags())) continue;
            addClassDesc(field.fieldTypeSymbol(), exposed);
            for (var attr : field.attributes()) collectPublicAttrTypes(attr, exposed);
        }
        for (MethodModel method : model.methods()) {
            if (!isExternallyVisible(method.flags())) continue;
            MethodTypeDesc desc = method.methodTypeSymbol();
            addClassDesc(desc.returnType(), exposed);
            for (int i = 0; i < desc.parameterCount(); i++) addClassDesc(desc.parameterType(i), exposed);
            for (var attr : method.attributes()) collectPublicAttrTypes(attr, exposed);
        }
        return exposed;
    }

    private static void collectPublicAttrTypes(java.lang.classfile.Attribute<?> attr, Set<String> exposed) {
        if (attr instanceof SignatureAttribute sig) {
            extractGenericRefs(sig.signature().stringValue(), exposed);
        } else if (attr instanceof ExceptionsAttribute exAttr) {
            for (ClassEntry ce : exAttr.exceptions()) exposed.add(internalToDot(ce.asInternalName()));
        } else if (attr instanceof RuntimeVisibleAnnotationsAttribute vis) {
            collectAnnotationNames(vis.annotations(), exposed);
        } else if (attr instanceof RuntimeInvisibleAnnotationsAttribute invis) {
            collectAnnotationNames(invis.annotations(), exposed);
        } else if (attr instanceof RuntimeVisibleParameterAnnotationsAttribute visParam) {
            for (List<Annotation> paramAnns : visParam.parameterAnnotations()) collectAnnotationNames(paramAnns, exposed);
        } else if (attr instanceof RuntimeInvisibleParameterAnnotationsAttribute invisParam) {
            for (List<Annotation> paramAnns : invisParam.parameterAnnotations()) collectAnnotationNames(paramAnns, exposed);
        } else if (attr instanceof RecordAttribute rec) {
            for (RecordComponentInfo comp : rec.components()) {
                for (var compAttr : comp.attributes()) collectPublicAttrTypes(compAttr, exposed);
            }
        }
    }

    private static boolean isExternallyVisible(AccessFlags flags) {
        return (flags.has(AccessFlag.PUBLIC) || flags.has(AccessFlag.PROTECTED))
                && !flags.has(AccessFlag.SYNTHETIC)
                && !flags.has(AccessFlag.BRIDGE);
    }

    private static void addClassDesc(ClassDesc desc, Set<String> out) {
        ClassDesc base = desc;
        while (base.isArray()) {
            base = base.componentType();
        }
        if (base.isClassOrInterface()) {
            String raw = base.descriptorString();
            if (raw.startsWith("L") && raw.endsWith(";")) {
                out.add(internalToDot(raw.substring(1, raw.length() - 1)));
            }
        }
    }

    private static void extractGenericRefs(String signature, Set<String> out) {
        Matcher matcher = GENERIC_CLASS_REF.matcher(signature);
        while (matcher.find()) {
            out.add(internalToDot(matcher.group(1)));
        }
    }

    private static void collectAnnotationNames(List<Annotation> list, Set<String> out) {
        for (Annotation ann : list) {
            String desc = ann.className().stringValue();
            if (desc.startsWith("L") && desc.endsWith(";")) {
                out.add(internalToDot(desc.substring(1, desc.length() - 1)));
            }
        }
    }

    private static List<String> detectCycles(Map<String, Set<String>> edges) {
        Map<String, Integer> color = new HashMap<>();
        Deque<String> stack = new ArrayDeque<>();
        List<String> cycles = new ArrayList<>();
        for (String node : edges.keySet()) {
            if (color.getOrDefault(node, 0) == 0) {
                dfs(node, edges, color, stack, cycles);
            }
        }
        return cycles;
    }

    private static void dfs(
            String u,
            Map<String, Set<String>> edges,
            Map<String, Integer> color,
            Deque<String> stack,
            List<String> cycles
    ) {
        color.put(u, 1);
        stack.push(u);
        for (String v : edges.getOrDefault(u, Set.of())) {
            int state = color.getOrDefault(v, 0);
            if (state == 1) {
                cycles.add(formatCycle(stack, v));
            } else if (state == 0 && edges.containsKey(v)) {
                dfs(v, edges, color, stack, cycles);
            }
        }
        stack.pop();
        color.put(u, 2);
    }

    private static String formatCycle(Deque<String> stack, String target) {
        List<String> path = new ArrayList<>();
        for (String node : stack) {
            path.add(node);
            if (node.equals(target)) break;
        }
        List<String> ordered = path.reversed();
        ordered.add(target);
        return String.join(" -> ", ordered);
    }

    private static Path resolveClassesDirectory(Class<?> anchorClass) {
        try {
            return Path.of(anchorClass.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed resolving bytecode location for " + anchorClass.getName(), ex);
        }
    }

    private static String internalToDot(String internal) {
        return internal.replace('/', '.');
    }

    private static String packageOf(String className) {
        int idx = className.lastIndexOf('.');
        return idx > 0 ? className.substring(0, idx) : "";
    }

    private static String sliceOf(String pkg, String basePrefix) {
        if (!pkg.startsWith(basePrefix)) return null;
        String rest = pkg.substring(basePrefix.length());
        int dot = rest.indexOf('.');
        return dot >= 0 ? rest.substring(0, dot) : rest;
    }
}
