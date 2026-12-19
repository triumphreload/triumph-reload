package com.triumphinteractive.reload.verification;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OwnedProcessCleanupTest {
    @Test
    void waitsForExitCompletionAfterProcessIsNoLongerAlive() throws Exception {
        CompletableFuture<ProcessHandle> exit = new CompletableFuture<>();
        CountDownLatch exitObserved = new CountDownLatch(1);
        ProcessHandle handle = new InactiveProcessHandle(exit, exitObserved);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var cleanup = executor.submit(() -> OwnedProcessCleanup.stopOwnedDescendants(Set.of(handle), Duration.ofSeconds(1)));
            assertTrue(exitObserved.await(1, TimeUnit.SECONDS));
            assertFalse(cleanup.isDone());
            exit.complete(handle);
            assertTrue(cleanup.get(1, TimeUnit.SECONDS));
        }
    }

    private record InactiveProcessHandle(CompletableFuture<ProcessHandle> exit, CountDownLatch exitObserved)
        implements ProcessHandle {
        @Override
        public long pid() {
            return Long.MAX_VALUE;
        }

        @Override
        public Optional<ProcessHandle> parent() {
            return Optional.empty();
        }

        @Override
        public Stream<ProcessHandle> children() {
            return Stream.empty();
        }

        @Override
        public Stream<ProcessHandle> descendants() {
            return Stream.empty();
        }

        @Override
        public Info info() {
            return ProcessHandle.current().info();
        }

        @Override
        public CompletableFuture<ProcessHandle> onExit() {
            exitObserved.countDown();
            return exit;
        }

        @Override
        public boolean supportsNormalTermination() {
            return true;
        }

        @Override
        public boolean destroy() {
            return true;
        }

        @Override
        public boolean destroyForcibly() {
            return true;
        }

        @Override
        public boolean isAlive() {
            return false;
        }

        @Override
        public int compareTo(ProcessHandle other) {
            return Long.compare(pid(), other.pid());
        }
    }
}
