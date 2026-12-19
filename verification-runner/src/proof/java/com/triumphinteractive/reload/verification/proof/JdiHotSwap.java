package com.triumphinteractive.reload.verification.proof;

import com.sun.jdi.Bootstrap;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.AttachingConnector;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.IllegalConnectorArgumentsException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * JDWP HotSwap: redefine already-loaded classes from compiled bytes.
 * This is the IntelliJ debugger “Reload Changed Classes” mechanism. The comparison
 * harness runs it on enhanced JBR with {@code -XX:+AllowEnhancedClassRedefinition}.
 */
final class JdiHotSwap implements AutoCloseable {
    private final VirtualMachine virtualMachine;
    private Double lastRedefineMillis;

    private JdiHotSwap(final VirtualMachine virtualMachine) {
        this.virtualMachine = virtualMachine;
    }

    static JdiHotSwap attach(final String host, final int port) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 20; attempt++) {
            try {
                return attachOnce(host, port);
            } catch (IOException exception) {
                last = exception;
                try {
                    Thread.sleep(250);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while attaching JDWP to " + host + ":" + port, interrupted);
                }
            }
        }
        throw last == null ? new IOException("Could not attach JDWP to " + host + ":" + port) : last;
    }

    private static JdiHotSwap attachOnce(final String host, final int port) throws IOException {
        AttachingConnector connector = null;
        for (final AttachingConnector candidate : Bootstrap.virtualMachineManager().attachingConnectors()) {
            if ("dt_socket".equals(candidate.transport().name())) {
                connector = candidate;
                break;
            }
        }
        if (connector == null) {
            throw new IOException("No JDWP socket attaching connector is available");
        }
        final Map<String, Connector.Argument> arguments = connector.defaultArguments();
        arguments.get("hostname").setValue(host);
        arguments.get("port").setValue(Integer.toString(port));
        final Connector.Argument timeout = arguments.get("timeout");
        if (timeout != null) {
            timeout.setValue("5000");
        }
        try {
            return new JdiHotSwap(connector.attach(arguments));
        } catch (IllegalConnectorArgumentsException exception) {
            throw new IOException("Could not attach JDWP to " + host + ":" + port, exception);
        }
    }

    String redefineFrom(final Path classOutput, final List<String> binaryNames) {
        return redefineFrom(classOutput, binaryNames, false);
    }

    String redefineChangedFrom(final Path classOutput, final List<String> binaryNames) {
        return redefineFrom(classOutput, binaryNames, true);
    }

    private String redefineFrom(final Path classOutput, final List<String> binaryNames, final boolean exact) {
        lastRedefineMillis = null;
        if (!virtualMachine.canRedefineClasses()) {
            return "jvm-hotswap-unsupported";
        }
        final Map<ReferenceType, byte[]> definitions = new HashMap<>();
        try {
            for (final ReferenceType type : virtualMachine.allClasses()) {
                if (exact ? !binaryNames.contains(type.name())
                    : binaryNames.stream().noneMatch(name -> matches(type.name(), name))) {
                    continue;
                }
                final Path classFile = classOutput.resolve(type.name().replace('.', '/') + ".class");
                if (!Files.isRegularFile(classFile)) {
                    continue;
                }
                definitions.put(type, Files.readAllBytes(classFile));
            }
        } catch (IOException exception) {
            return "compile-output-unreadable:" + exception.getMessage();
        }
        if (definitions.isEmpty()) {
            return "no-loaded-class:" + binaryNames;
        }
        return redefine(definitions);
    }

    private String redefine(final Map<ReferenceType, byte[]> definitions) {
        final String names = definitions.keySet().stream().map(ReferenceType::name).sorted()
            .collect(java.util.stream.Collectors.joining(";"));
        final long started = System.nanoTime();
        try {
            virtualMachine.redefineClasses(definitions);
            return "redefined:" + names;
        } catch (Exception | LinkageError exception) {
            final String message = exception.getMessage() == null
                ? exception.getClass().getSimpleName()
                : exception.getMessage().replace('\n', ' ');
            return "rejected:classes=" + names + ":" + exception.getClass().getSimpleName() + ":" + message;
        } finally {
            lastRedefineMillis = (System.nanoTime() - started) / 1_000_000.0;
        }
    }

    Double lastRedefineMillis() {
        return lastRedefineMillis;
    }

    @SuppressWarnings("deprecation")
    String enhancedControl() throws IOException {
        final String name = ComparisonApplication.PlainControl.class.getName();
        final byte[] baseline;
        try (var stream = ComparisonApplication.PlainControl.class.getResourceAsStream("ComparisonApplication$PlainControl.class")) {
            if (stream == null) {
                throw new IOException("Missing plain JDWP control bytecode");
            }
            baseline = stream.readAllBytes();
        }
        final ClassReader reader = new ClassReader(baseline);
        final ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(writer, 0);
        final MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, "addedControlMethod", "()I", null, null);
        method.visitCode();
        method.visitInsn(Opcodes.ICONST_2);
        method.visitInsn(Opcodes.IRETURN);
        method.visitMaxs(1, 1);
        method.visitEnd();
        writer.visitEnd();
        final List<ReferenceType> loaded = virtualMachine.classesByName(name);
        final String result = loaded.size() == 1
            ? redefine(Map.of(loaded.get(0), writer.toByteArray())) : "no-loaded-class:" + name;
        return "canAddMethod=" + virtualMachine.canAddMethod()
            + ";canUnrestrictedlyRedefineClasses=" + virtualMachine.canUnrestrictedlyRedefineClasses()
            + ";addSucceeded=" + result.startsWith("redefined:") + ";" + result;
    }

    private static boolean matches(final String loaded, final String binaryName) {
        return loaded.equals(binaryName) || loaded.startsWith(binaryName + "$");
    }

    @Override
    public void close() {
        virtualMachine.dispose();
    }
}
