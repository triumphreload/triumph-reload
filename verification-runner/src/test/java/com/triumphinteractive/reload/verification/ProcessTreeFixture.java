package com.triumphinteractive.reload.verification;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

public final class ProcessTreeFixture {
    private ProcessTreeFixture() {
    }

    public static void main(String[] arguments) throws Exception {
        if (arguments.length == 1 && "child".equals(arguments[0])) {
            Thread.sleep(30_000);
            return;
        }
        if (arguments.length == 1 && "overflow".equals(arguments[0])) {
            byte[] output = new byte[FiniteProcessRunner.MAX_CAPTURED_BYTES * 2];
            Arrays.fill(output, (byte) 'x');
            System.out.write(output);
            System.err.write(output);
            System.out.flush();
            System.err.flush();
            return;
        }
        Path java = Path.of(System.getProperty("java.home"), "bin", JbrDiscoverer.isWindows() ? "java.exe" : "java");
        Process child = new ProcessBuilder(java.toString(), "-cp", System.getProperty("java.class.path"),
            ProcessTreeFixture.class.getName(), "child").start();
        if (arguments.length == 2) {
            publishPid(Path.of(arguments[1]), child.pid());
        }
        System.out.println(child.pid());
        System.out.flush();
        if (arguments.length >= 1 && "exit-after-child".equals(arguments[0])) {
            Thread.sleep(250);
            return;
        }
        Thread.sleep(30_000);
    }

    private static void publishPid(Path destination, long processId) throws Exception {
        Path absoluteDestination = destination.toAbsolutePath();
        Path temporary = Files.createTempFile(absoluteDestination.getParent(), absoluteDestination.getFileName().toString(), ".tmp");
        try {
            Files.writeString(temporary, Long.toString(processId));
            Files.move(temporary, absoluteDestination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
