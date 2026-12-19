package com.triumphinteractive.reload.grails;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

final class FrameworkIndyControllers {
    private static final Handle CONCAT = new Handle(
        Opcodes.H_INVOKESTATIC,
        "java/lang/invoke/StringConcatFactory",
        "makeConcatWithConstants",
        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
            + "Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;",
        false);
    private static final Object[] RECIPE = {"\u0001"};
    private static final Loader LOADER = Loader.open();

    private FrameworkIndyControllers() {
    }

    static Class<?> constructorController() {
        return LOADER.controller("constructor");
    }

    static Class<?> helperController() {
        return LOADER.controller("helper");
    }

    static Class<?> lifecycleController() {
        return LOADER.controller("lifecycle");
    }

    private static final class Loader {
        private final Map<String, Class<?>> controllers = new LinkedHashMap<>();

        private Loader(final Map<String, Class<?>> controllers) {
            this.controllers.putAll(controllers);
        }

        private static Loader open() {
            try {
                return new Loader(define());
            } catch (final Exception exception) {
                throw new IllegalStateException(exception);
            }
        }

        private Class<?> controller(final String kind) {
            final Class<?> type = controllers.get(kind);
            if (type == null) {
                throw new IllegalStateException(kind);
            }
            return type;
        }

        private static Map<String, Class<?>> define() throws Exception {
            final Map<String, byte[]> bytes = new LinkedHashMap<>();
            final String constructor = "org/springframework/reload/FrameworkIndyConcatConstructor";
            final String helper = "org/springframework/reload/FrameworkIndyConcatHelper";
            final String lifecycle = "org/springframework/reload/FrameworkIndyConcatLifecycle";
            bytes.put(constructor + ".class", framework(constructor, FrameworkIndyControllers::constructorBody));
            bytes.put(helper + ".class", framework(helper, FrameworkIndyControllers::helperBody));
            bytes.put(lifecycle + ".class", framework(lifecycle, FrameworkIndyControllers::lifecycleBody));
            final String constructorController = "com/triumphinteractive/reload/grails/IndyConcatConstructorController";
            final String helperController = "com/triumphinteractive/reload/grails/IndyConcatHelperController";
            final String lifecycleController = "com/triumphinteractive/reload/grails/IndyConcatLifecycleController";
            bytes.put(constructorController + ".class",
                FrameworkIndyControllers.controller(constructorController, constructor));
            bytes.put(helperController + ".class",
                FrameworkIndyControllers.controller(helperController, helper));
            bytes.put(lifecycleController + ".class",
                FrameworkIndyControllers.controller(lifecycleController, lifecycle));
            final Path root = Files.createTempDirectory("triumph-indy-controllers");
            for (final Map.Entry<String, byte[]> entry : bytes.entrySet()) {
                Path file = root;
                for (final String part : entry.getKey().split("/")) {
                    file = file.resolve(part);
                }
                Files.createDirectories(file.getParent());
                Files.write(file, entry.getValue());
            }
            final URLClassLoader loader = new URLClassLoader(
                new URL[] {root.toUri().toURL()},
                FrameworkIndyControllers.class.getClassLoader());
            final Map<String, Class<?>> types = new LinkedHashMap<>();
            types.put("constructor", loader.loadClass(constructorController.replace('/', '.')));
            types.put("helper", loader.loadClass(helperController.replace('/', '.')));
            types.put("lifecycle", loader.loadClass(lifecycleController.replace('/', '.')));
            return types;
        }
    }

    private static byte[] framework(final String internalName, final Consumer<ClassWriter> body) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null,
            "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PROTECTED, "cached", "Ljava/lang/String;", null, null).visitEnd();
        body.accept(writer);
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void constructorBody(final ClassWriter writer) {
        final String owner = "org/springframework/reload/FrameworkIndyConcatConstructor";
        method(writer, Opcodes.ACC_PUBLIC, "<init>", "()V", visitor -> {
            visitor.visitVarInsn(Opcodes.ALOAD, 0);
            visitor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            concatThis(visitor, owner);
            visitor.visitInsn(Opcodes.RETURN);
        });
    }

    private static void helperBody(final ClassWriter writer) {
        final String owner = "org/springframework/reload/FrameworkIndyConcatHelper";
        method(writer, Opcodes.ACC_PUBLIC, "<init>", "()V", visitor -> {
            visitor.visitVarInsn(Opcodes.ALOAD, 0);
            visitor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            visitor.visitVarInsn(Opcodes.ALOAD, 0);
            visitor.visitMethodInsn(Opcodes.INVOKESPECIAL, owner, "capture", "()V", false);
            visitor.visitInsn(Opcodes.RETURN);
        });
        method(writer, Opcodes.ACC_PRIVATE, "capture", "()V", visitor -> {
            concatThis(visitor, owner);
            visitor.visitInsn(Opcodes.RETURN);
        });
    }

    private static void lifecycleBody(final ClassWriter writer) {
        final String owner = "org/springframework/reload/FrameworkIndyConcatLifecycle";
        method(writer, Opcodes.ACC_PUBLIC, "<init>", "()V", visitor -> {
            visitor.visitVarInsn(Opcodes.ALOAD, 0);
            visitor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            visitor.visitInsn(Opcodes.RETURN);
        });
        method(writer, Opcodes.ACC_PUBLIC, "afterPropertiesSet", "()V", visitor -> {
            concatThis(visitor, owner);
            visitor.visitInsn(Opcodes.RETURN);
        });
    }

    private static void concatThis(final MethodVisitor visitor, final String owner) {
        visitor.visitVarInsn(Opcodes.ALOAD, 0);
        visitor.visitVarInsn(Opcodes.ALOAD, 0);
        visitor.visitInvokeDynamicInsn(
            "makeConcatWithConstants",
            "(L" + owner + ";)Ljava/lang/String;",
            CONCAT,
            RECIPE);
        visitor.visitFieldInsn(Opcodes.PUTFIELD, owner, "cached", "Ljava/lang/String;");
    }

    private static byte[] controller(final String internalName, final String superclass) {
        final ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, superclass, null);
        writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "calls", "Ljava/util/List;", null, null).visitEnd();
        method(writer, Opcodes.ACC_STATIC, "<clinit>", "()V", visitor -> {
            visitor.visitTypeInsn(Opcodes.NEW, "java/util/ArrayList");
            visitor.visitInsn(Opcodes.DUP);
            visitor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/ArrayList", "<init>", "()V", false);
            visitor.visitFieldInsn(Opcodes.PUTSTATIC, internalName, "calls", "Ljava/util/List;");
            visitor.visitInsn(Opcodes.RETURN);
        });
        method(writer, Opcodes.ACC_PUBLIC, "<init>", "()V", visitor -> {
            visitor.visitVarInsn(Opcodes.ALOAD, 0);
            visitor.visitMethodInsn(Opcodes.INVOKESPECIAL, superclass, "<init>", "()V", false);
            visitor.visitInsn(Opcodes.RETURN);
        });
        method(writer, Opcodes.ACC_PUBLIC, "index", "()Ljava/lang/String;", visitor -> {
            visitor.visitVarInsn(Opcodes.ALOAD, 0);
            visitor.visitFieldInsn(Opcodes.GETFIELD, superclass, "cached", "Ljava/lang/String;");
            visitor.visitInsn(Opcodes.ARETURN);
        });
        method(writer, Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "getNamespace", "()Ljava/lang/String;", visitor -> {
            record(visitor, internalName, "getNamespace");
            visitor.visitLdcInsn("ns");
            visitor.visitInsn(Opcodes.ARETURN);
        });
        method(writer, Opcodes.ACC_PRIVATE, "evidence", "()Ljava/lang/String;", visitor -> {
            visitor.visitLdcInsn("old");
            visitor.visitInsn(Opcodes.ARETURN);
        });
        method(writer, Opcodes.ACC_PUBLIC, "toString", "()Ljava/lang/String;", visitor -> {
            record(visitor, internalName, "toString");
            visitor.visitVarInsn(Opcodes.ALOAD, 0);
            visitor.visitMethodInsn(Opcodes.INVOKESPECIAL, internalName, "evidence", "()Ljava/lang/String;", false);
            visitor.visitInsn(Opcodes.ARETURN);
        });
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void record(final MethodVisitor visitor, final String owner, final String event) {
        visitor.visitFieldInsn(Opcodes.GETSTATIC, owner, "calls", "Ljava/util/List;");
        visitor.visitLdcInsn(event);
        visitor.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z", true);
        visitor.visitInsn(Opcodes.POP);
    }

    private static void method(
        final ClassWriter writer,
        final int access,
        final String name,
        final String descriptor,
        final Consumer<MethodVisitor> body
    ) {
        final MethodVisitor visitor = writer.visitMethod(access, name, descriptor, null, null);
        visitor.visitCode();
        body.accept(visitor);
        visitor.visitMaxs(0, 0);
        visitor.visitEnd();
    }
}
