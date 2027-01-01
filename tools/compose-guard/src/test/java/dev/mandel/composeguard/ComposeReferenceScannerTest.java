package dev.mandel.composeguard;

import org.junit.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ComposeReferenceScannerTest {
    private static byte[] buildClass(
            String name,
            String superName,
            String sourceFile,
            String outerClass,
            String outerMethod,
            String outerMethodDesc,
            List<String> fields,
            String refName,
            String methodName,
            String methodDesc,
            String allocatedType
    ) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, name, null, superName, null);
        if (sourceFile != null) cw.visitSource(sourceFile, null);
        if (outerClass != null) cw.visitOuterClass(outerClass, outerMethod, outerMethodDesc);
        for (String field : fields) {
            cw.visitField(Opcodes.ACC_FINAL, field, "Ljava/lang/Object;", null, null).visitEnd();
        }
        if (refName != null) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitLdcInsn(refName);
            mv.visitLdcInsn("sig()V");
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "(Ljava/lang/String;Ljava/lang/String;)V", false);
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(3, 1);
            mv.visitEnd();
        }
        if (methodName != null) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, methodName, methodDesc, null, null);
            mv.visitCode();
            if (allocatedType != null) {
                mv.visitTypeInsn(Opcodes.NEW, allocatedType);
                mv.visitInsn(Opcodes.POP);
            }
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(2, 2);
            mv.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    public void flagsCapturingLocalRefInsideComposable() {
        byte[] outer = buildClass("p/ScreenKt", "java/lang/Object", "Screen.kt",
                null, null, null, List.of(), null,
                "Screen", "(Landroidx/compose/runtime/Composer;I)V", "p/ScreenKt$Screen$1");
        byte[] ref = buildClass("p/ScreenKt$Screen$1", "kotlin/jvm/internal/FunctionReferenceImpl", "Screen.kt",
                "p/ScreenKt", "Screen", "(Landroidx/compose/runtime/Composer;I)V",
                List.of("$query"), "submit", null, null, null);

        List<ComposeReferenceScanner.Finding> findings = new ComposeReferenceScanner().scanBytes(List.of(outer, ref));
        assertEquals(1, findings.size());
        assertEquals("submit", findings.get(0).functionName());
        assertEquals(List.of("$query"), findings.get(0).captures());
        assertTrue(findings.get(0).format().contains("Screen.kt"));
        assertTrue(findings.get(0).format().contains("::submit"));
    }

    @Test
    public void flagsCapturingLocalRefInsideNestedLazyScopeLambda() {
        byte[] outer = buildClass("p/ListKt", "java/lang/Object", "List.kt",
                null, null, null, List.of(), null,
                "ListPane", "(Landroidx/compose/runtime/Composer;I)V", "p/ListKt$ListPane$1");
        byte[] lazyLambda = buildClass("p/ListKt$ListPane$1", "java/lang/Object", "List.kt",
                "p/ListKt", "ListPane", "(Landroidx/compose/runtime/Composer;I)V",
                List.of(), null, "invoke", "(Ljava/lang/Object;)V", "p/ListKt$ListPane$1$1");
        byte[] ref = buildClass("p/ListKt$ListPane$1$1", "kotlin/jvm/internal/FunctionReferenceImpl", "List.kt",
                "p/ListKt$ListPane$1", "invoke", "(Ljava/lang/Object;)V",
                List.of("$onQuery"), "clear", null, null, null);

        List<ComposeReferenceScanner.Finding> findings = new ComposeReferenceScanner().scanBytes(List.of(outer, lazyLambda, ref));
        assertEquals(1, findings.size());
        assertEquals("clear", findings.get(0).functionName());
    }

    @Test
    public void allowsBoundMemberRefWithoutCapturedLocals() {
        byte[] outer = buildClass("p/ScreenKt", "java/lang/Object", "Screen.kt",
                null, null, null, List.of(), null,
                "Screen", "(Landroidx/compose/runtime/Composer;I)V", "p/ScreenKt$Screen$1");
        byte[] bound = buildClass("p/ScreenKt$Screen$1", "kotlin/jvm/internal/FunctionReferenceImpl", "Screen.kt",
                "p/ScreenKt", "Screen", "(Landroidx/compose/runtime/Composer;I)V",
                List.of(), "revoke", null, null, null);

        assertTrue(new ComposeReferenceScanner().scanBytes(List.of(outer, bound)).isEmpty());
    }

    @Test
    public void ignoresCapturingLocalRefOutsideCompose() {
        byte[] service = buildClass("p/Worker", "java/lang/Object", "Worker.kt",
                null, null, null, List.of(), null,
                "submit", "(Ljava/lang/String;)V", "p/Worker$submit$1");
        byte[] ref = buildClass("p/Worker$submit$1", "kotlin/jvm/internal/FunctionReferenceImpl", "Worker.kt",
                "p/Worker", "submit", "(Ljava/lang/String;)V",
                List.of("$callback"), "fail", null, null, null);

        assertTrue(new ComposeReferenceScanner().scanBytes(List.of(service, ref)).isEmpty());
    }
}
