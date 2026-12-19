package com.triumphinteractive.reload.verify;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Executes the redefinition limits of the running JVM and prints a verdict per case.
 * Exit code 0 means every case behaved as the architecture assumes.
 */
public final class LimitProbe {

    private static int failures;

    public static void main(String[] args) throws Exception {
        boolean simulatedUnexpectedFailure = args.length == 2 && "--simulate-unexpected".equals(args[0]);
        if (!simulatedUnexpectedFailure && args.length != 1) {
            System.out.println("FATAL: expected an output directory or --simulate-unexpected <missing|malformed|runtime|linkage>");
            System.exit(2);
        }

        Instrumentation inst = ProbeAgent.instrumentation();
        if (inst == null) {
            System.out.println("FATAL: agent not attached");
            System.exit(2);
        }

        if (simulatedUnexpectedFailure) {
            simulateUnexpectedFailure(inst, args[1]);
            finish();
            return;
        }

        System.out.println("vm.name    = " + System.getProperty("java.vm.name"));
        System.out.println("vm.vendor  = " + System.getProperty("java.vm.vendor"));
        System.out.println("vm.version = " + System.getProperty("java.vm.version"));
        System.out.println("redefine   = " + inst.isRedefineClassesSupported());
        System.out.println("retransform= " + inst.isRetransformClassesSupported());
        System.out.println();

        Target live = new Target();
        System.out.println("live instance created, greet() = " + live.greet());
        System.out.println("live instance origin  = " + live.origin());
        System.out.println();

        Path base = Path.of(args[0]);
        String classPath = "com/triumphinteractive/reload/verify/Target.class";

        expectSuccess(inst, live, base.resolve("v2-body-only").resolve(classPath),
                "CASE 1 body-only change", "v2-body-changed");

        expectFailure(inst, base.resolve("v3-added-method").resolve(classPath),
                "CASE 2 added method");

        expectFailure(inst, base.resolve("v4-added-field").resolve(classPath),
                "CASE 3 added field");

        System.out.println();
        System.out.println("live instance survived all cases, greet() = " + live.greet());
        System.out.println("live instance origin still = " + live.origin());
        System.out.println();
        finish();
    }

    private static void expectSuccess(Instrumentation inst, Target live, Path bytes,
                                      String label, String expectedGreeting) throws Exception {
        try {
            inst.redefineClasses(new ClassDefinition(Target.class, Files.readAllBytes(bytes)));
            String actual = live.greet();
            if (expectedGreeting.equals(actual)) {
                System.out.println(label + ": SUCCEEDED as expected; existing instance now returns \""
                        + actual + "\"");
            } else {
                failures++;
                System.out.println(label + ": DEVIATION - expected \"" + expectedGreeting
                        + "\" but got \"" + actual + "\"");
            }
        } catch (Throwable t) {
            failures++;
            System.out.println(label + ": DEVIATION - expected success but got "
                    + t.getClass().getName() + ": " + t.getMessage());
        }
    }

    private static void expectFailure(Instrumentation inst, Path bytes, String label) throws Exception {
        expectStructuralRejection(label, () ->
                inst.redefineClasses(new ClassDefinition(Target.class, Files.readAllBytes(bytes))));
    }

    private static void expectStructuralRejection(String label, RedefinitionAttempt attempt) {
        try {
            attempt.redefine();
            failures++;
            System.out.println(label + ": DEVIATION - the JVM ACCEPTED a structural change");
        } catch (UnsupportedOperationException e) {
            if (isStructuralRedefinitionRejection(e)) {
                System.out.println(label + ": REJECTED as expected -> "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
            } else {
                unexpectedFailure(label, e);
            }
        } catch (Throwable t) {
            unexpectedFailure(label, t);
        }
    }

    private static boolean isStructuralRedefinitionRejection(UnsupportedOperationException exception) {
        String message = exception.getMessage();
        if (message == null) {
            return false;
        }
        String normalized = message.toLowerCase(Locale.ROOT);
        return normalized.contains("redefin")
                && (normalized.contains("add a method")
                || normalized.contains("add method")
                || normalized.contains("add a field")
                || normalized.contains("add field")
                || normalized.contains("schema"));
    }

    private static void unexpectedFailure(String label, Throwable failure) {
        failures++;
        System.out.println(label + ": UNEXPECTED FAILURE - "
                + failure.getClass().getName() + ": " + failure.getMessage());
    }

    private static void simulateUnexpectedFailure(Instrumentation inst, String type) {
        switch (type) {
            case "missing" -> expectStructuralRejection("SIMULATED missing class bytes", () ->
                    Files.readAllBytes(Path.of("missing-Target.class")));
            case "malformed" -> expectStructuralRejection("SIMULATED malformed class bytes", () ->
                    inst.redefineClasses(new ClassDefinition(Target.class, new byte[]{0, 1, 2, 3})));
            case "runtime" -> expectStructuralRejection("SIMULATED unexpected runtime", () -> {
                throw new IllegalStateException("simulated runtime failure");
            });
            case "linkage" -> expectStructuralRejection("SIMULATED unexpected linkage", () -> {
                throw new LinkageError("simulated linkage failure");
            });
            default -> {
                System.out.println("FATAL: unsupported unexpected simulation " + type);
                System.exit(2);
            }
        }
    }

    private static void finish() {
        System.out.println(failures == 0 ? "VERDICT: all cases behaved as assumed"
                : "VERDICT: " + failures + " case(s) deviated");
        System.exit(failures == 0 ? 0 : 1);
    }

    @FunctionalInterface
    private interface RedefinitionAttempt {
        void redefine() throws Throwable;
    }
}
