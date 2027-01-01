package dev.mandel.composeguard;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * ASM bytecode scanner that rejects capturing local function references (::localFn)
 * originating inside Jetpack Compose code.
 *
 * Kotlin compiles capturing ::localFn references to FunctionReferenceImpl /
 * AdaptedFunctionReference subclasses whose inherited equals() ignores captured
 * local variables, causing Compose's Composer.changed() / rememberUpdatedState()
 * to treat stale closures as equal across recompositions.
 */
public final class ComposeReferenceScanner {
    static final String COMPOSER_DESC = "Landroidx/compose/runtime/Composer;";
    static final Set<String> FUNCTION_REFERENCE_BASES = Set.of(
            "kotlin/jvm/internal/FunctionReference",
            "kotlin/jvm/internal/FunctionReferenceImpl",
            "kotlin/jvm/internal/AdaptedFunctionReference"
    );

    public record Finding(String className, String sourceFile, String functionName, List<String> captures) {
        public String format() {
            String src = sourceFile != null ? sourceFile : className;
            String fn = functionName != null ? "::" + functionName : "<local function ref>";
            String replacement = functionName != null ? "{ " + functionName + "(...) }" : "a lambda";
            return src + " (" + className.replace('/', '.') + "): " + fn
                    + " captures " + captures + " — replace with " + replacement;
        }
    }

    private static final class ClassInfo {
        final String name;
        String superName;
        String sourceFile;
        String outerClass;
        String outerMethod;
        String outerMethodDesc;
        String refFunctionName;
        final List<String> capturedFields = new ArrayList<>();
        final Map<String, Boolean> composableMethods = new HashMap<>();
        final Map<String, Set<String>> allocatedByMethod = new HashMap<>();

        ClassInfo(String name) {
            this.name = name;
        }
    }

    public record ScanResult(int scannedClasses, List<Finding> findings) {}

    public ScanResult scan(List<File> dirs, List<File> jars) throws IOException {
        Map<String, ClassInfo> classes = new HashMap<>();
        for (File dir : dirs) {
            if (dir == null || !dir.isDirectory()) continue;
            try (Stream<Path> walk = Files.walk(dir.toPath())) {
                List<Path> files = walk.filter(p -> p.toString().endsWith(".class")).toList();
                for (Path p : files) {
                    try (InputStream in = Files.newInputStream(p)) {
                        readClass(in, classes);
                    }
                }
            }
        }
        for (File jar : jars) {
            if (jar == null || !jar.isFile()) continue;
            try (JarFile jf = new JarFile(jar)) {
                Enumeration<JarEntry> entries = jf.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    if (!entry.isDirectory() && entry.getName().endsWith(".class")) {
                        try (InputStream in = jf.getInputStream(entry)) {
                            readClass(in, classes);
                        }
                    }
                }
            }
        }
        return new ScanResult(classes.size(), analyze(classes));
    }

    List<Finding> scanBytes(List<byte[]> classBytes) {
        Map<String, ClassInfo> classes = new HashMap<>();
        for (byte[] bytes : classBytes) {
            readClass(new ClassReader(bytes), classes);
        }
        return analyze(classes);
    }

    private static void readClass(InputStream in, Map<String, ClassInfo> out) throws IOException {
        readClass(new ClassReader(in), out);
    }

    private static void readClass(ClassReader reader, Map<String, ClassInfo> out) {
        ClassInfo[] holder = new ClassInfo[1];
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                ClassInfo info = new ClassInfo(name);
                info.superName = superName;
                holder[0] = info;
                out.put(name, info);
            }

            @Override
            public void visitSource(String source, String debug) {
                if (holder[0] != null) holder[0].sourceFile = source;
            }

            @Override
            public void visitOuterClass(String owner, String name, String descriptor) {
                if (holder[0] != null) {
                    holder[0].outerClass = owner;
                    holder[0].outerMethod = name;
                    holder[0].outerMethodDesc = descriptor;
                }
            }

            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                if (holder[0] != null && (access & Opcodes.ACC_STATIC) == 0 && name.startsWith("$")) {
                    holder[0].capturedFields.add(name);
                }
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                ClassInfo info = holder[0];
                if (info == null) return null;
                String methodKey = name + descriptor;
                if (descriptor.contains(COMPOSER_DESC)) {
                    info.composableMethods.put(methodKey, true);
                }
                boolean isRefInit = "<init>".equals(name) && FUNCTION_REFERENCE_BASES.contains(info.superName);
                return new MethodVisitor(Opcodes.ASM9) {
                    private final List<String> ldcStrings = new ArrayList<>();

                    @Override
                    public void visitLdcInsn(Object value) {
                        if (isRefInit && value instanceof String s) {
                            ldcStrings.add(s);
                        }
                    }

                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if (opcode == Opcodes.NEW) {
                            info.allocatedByMethod.computeIfAbsent(methodKey, k -> new HashSet<>()).add(type);
                        }
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean isInterface) {
                        if (isRefInit && opcode == Opcodes.INVOKESPECIAL
                                && "<init>".equals(mName)
                                && FUNCTION_REFERENCE_BASES.contains(owner)
                                && ldcStrings.size() >= 2
                                && info.refFunctionName == null) {
                            // Kotlin passes (arity, [receiver,] ownerClass, name, signature, flags)
                            info.refFunctionName = ldcStrings.get(ldcStrings.size() - 2);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES);
    }

    private static List<Finding> analyze(Map<String, ClassInfo> classes) {
        // Reverse map: allocatedClass -> set of (allocatorClass, allocatorMethodKey)
        Map<String, List<String[]>> allocators = new HashMap<>();
        for (ClassInfo info : classes.values()) {
            for (Map.Entry<String, Set<String>> e : info.allocatedByMethod.entrySet()) {
                for (String target : e.getValue()) {
                    allocators.computeIfAbsent(target, k -> new ArrayList<>())
                            .add(new String[]{info.name, e.getKey()});
                }
            }
        }

        List<Finding> findings = new ArrayList<>();
        for (ClassInfo info : classes.values()) {
            if (!FUNCTION_REFERENCE_BASES.contains(info.superName)) continue;
            if (info.capturedFields.isEmpty()) continue;
            if (!originatesInCompose(info, classes, allocators)) continue;
            findings.add(new Finding(
                    info.name,
                    info.sourceFile,
                    info.refFunctionName,
                    Collections.unmodifiableList(new ArrayList<>(info.capturedFields))
            ));
        }
        findings.sort((a, b) -> a.format().compareTo(b.format()));
        return findings;
    }

    private static boolean originatesInCompose(
            ClassInfo candidate,
            Map<String, ClassInfo> classes,
            Map<String, List<String[]>> allocators
    ) {
        // BFS backwards through enclosing-method metadata and NEW allocation sites
        // to see whether this reference was created inside any @Composable scope.
        Set<String> visitedClasses = new HashSet<>();
        ArrayDeque<ClassInfo> queue = new ArrayDeque<>();
        queue.add(candidate);
        visitedClasses.add(candidate.name);

        while (!queue.isEmpty()) {
            ClassInfo cur = queue.poll();
            if (cur.outerMethodDesc != null && cur.outerMethodDesc.contains(COMPOSER_DESC)) {
                return true;
            }
            if (cur.outerClass != null) {
                ClassInfo outer = classes.get(cur.outerClass);
                if (outer != null) {
                    if (cur.outerMethod != null && cur.outerMethodDesc != null
                            && Boolean.TRUE.equals(outer.composableMethods.get(cur.outerMethod + cur.outerMethodDesc))) {
                        return true;
                    }
                    if (visitedClasses.add(outer.name)) {
                        queue.add(outer);
                    }
                }
            }
            List<String[]> sites = allocators.get(cur.name);
            if (sites != null) {
                for (String[] site : sites) {
                    String allocClass = site[0];
                    String allocMethod = site[1];
                    if (allocMethod.contains(COMPOSER_DESC)) {
                        return true;
                    }
                    ClassInfo owner = classes.get(allocClass);
                    if (owner != null && visitedClasses.add(owner.name)) {
                        queue.add(owner);
                    }
                }
            }
        }
        return false;
    }
}
