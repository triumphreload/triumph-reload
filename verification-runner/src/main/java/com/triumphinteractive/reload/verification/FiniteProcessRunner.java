package com.triumphinteractive.reload.verification;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class FiniteProcessRunner implements CommandExecutor {
    static final int MAX_CAPTURED_BYTES = 1_048_576;

    @Override
    public ProcessResult execute(CommandSpec command) throws IOException {
        ArrayList<String> commandLine = new ArrayList<>();
        commandLine.add(command.executable().toString());
        commandLine.addAll(command.arguments());
        Process process = new ProcessBuilder(commandLine)
            .directory(command.workingDirectory().toFile())
            .start();
        ExecutorService readers = Executors.newVirtualThreadPerTaskExecutor();
        Set<ProcessHandle> ownedDescendants = new LinkedHashSet<>();
        try {
            var output = readers.submit(new CappedStreamDrain(process.getInputStream(), MAX_CAPTURED_BYTES));
            var error = readers.submit(new CappedStreamDrain(process.getErrorStream(), MAX_CAPTURED_BYTES));
            boolean completed = waitForProcessAndTrackDescendants(process, ownedDescendants, command.timeout());
            if (!completed) {
                OwnedProcessCleanup.stop(process, ownedDescendants, command.timeout());
            } else if (!OwnedProcessCleanup.stopOwnedDescendants(ownedDescendants, command.timeout())) {
                throw new IOException("owned descendant process did not terminate");
            }
            long captureTimeout = Math.max(1, Math.min(command.timeout().toMillis(), Duration.ofSeconds(5).toMillis()));
            CappedStreamDrain.CapturedOutput standardOutput = output.get(captureTimeout, TimeUnit.MILLISECONDS);
            CappedStreamDrain.CapturedOutput standardError = error.get(captureTimeout, TimeUnit.MILLISECONDS);
            return new ProcessResult(completed ? process.exitValue() : -1, standardOutput.text(), standardError.text(), !completed,
                standardOutput.truncated(), standardError.truncated());
        } catch (InterruptedException exception) {
            OwnedProcessCleanup.stop(process, ownedDescendants, command.timeout());
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while running " + command.executable(), exception);
        } catch (ExecutionException | TimeoutException exception) {
            OwnedProcessCleanup.stop(process, ownedDescendants, command.timeout());
            throw new IOException("Could not capture output from " + command.executable(), exception.getCause());
        } finally {
            if (process.isAlive()) {
                OwnedProcessCleanup.stop(process, ownedDescendants, command.timeout());
            }
            OwnedProcessCleanup.stopOwnedDescendants(ownedDescendants, command.timeout());
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
            closeQuietly(process.getOutputStream());
            readers.shutdownNow();
        }
    }

    private static boolean waitForProcessAndTrackDescendants(Process process, Set<ProcessHandle> ownedDescendants, Duration timeout)
        throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            ownedDescendants.addAll(process.toHandle().descendants().toList());
            if (process.waitFor(50, TimeUnit.MILLISECONDS)) {
                ownedDescendants.addAll(process.toHandle().descendants().toList());
                return true;
            }
        }
        ownedDescendants.addAll(process.toHandle().descendants().toList());
        return false;
    }

    private static void closeQuietly(java.io.Closeable stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // The process may already have closed its streams.
        }
    }
}
