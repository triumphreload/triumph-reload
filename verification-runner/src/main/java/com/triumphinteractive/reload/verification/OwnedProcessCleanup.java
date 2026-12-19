package com.triumphinteractive.reload.verification;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class OwnedProcessCleanup {
    private OwnedProcessCleanup() {
    }

    static void stop(Process process, Set<ProcessHandle> ownedDescendants, Duration timeout) {
        long deadline = System.nanoTime() + Math.min(timeout.toNanos(), Duration.ofSeconds(5).toNanos());
        Map<ProcessHandle, CompletableFuture<ProcessHandle>> watched = new LinkedHashMap<>();
        boolean forcibly = false;
        do {
            ownedDescendants.addAll(process.toHandle().descendants().toList());
            Set<ProcessHandle> handles = new LinkedHashSet<>(ownedDescendants);
            handles.add(process.toHandle());
            watch(handles, watched);
            destroy(handles, forcibly);
            forcibly = true;
            if (watched.keySet().stream().noneMatch(ProcessHandle::isAlive)) {
                break;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            }
        } while (System.nanoTime() < deadline);
        awaitExit(watched, deadline);
    }

    static boolean stopOwnedDescendants(Set<ProcessHandle> ownedDescendants, Duration timeout) {
        long deadline = System.nanoTime() + Math.min(timeout.toNanos(), Duration.ofSeconds(5).toNanos());
        return stop(new LinkedHashSet<>(ownedDescendants), deadline);
    }

    private static boolean stop(Set<ProcessHandle> handles, long deadline) {
        Map<ProcessHandle, CompletableFuture<ProcessHandle>> watched = new LinkedHashMap<>();
        watch(handles, watched);
        destroy(handles, false);
        try {
            while (handles.stream().anyMatch(ProcessHandle::isAlive) && System.nanoTime() < deadline) {
                destroy(handles, true);
                Thread.sleep(50);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
        return awaitExit(watched, deadline);
    }

    private static void watch(Set<ProcessHandle> handles, Map<ProcessHandle, CompletableFuture<ProcessHandle>> watched) {
        handles.forEach(handle -> watched.computeIfAbsent(handle, ProcessHandle::onExit));
    }

    private static boolean awaitExit(Map<ProcessHandle, CompletableFuture<ProcessHandle>> watched, long deadline) {
        try {
            for (CompletableFuture<ProcessHandle> exit : watched.values()) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                exit.get(remaining, TimeUnit.NANOSECONDS);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException exception) {
            return false;
        }
        return watched.keySet().stream().noneMatch(ProcessHandle::isAlive);
    }

    private static void destroy(Set<ProcessHandle> handles, boolean forcibly) {
        handles.forEach(handle -> destroy(handle, forcibly));
    }

    private static void destroy(ProcessHandle handle, boolean forcibly) {
        if (handle.isAlive()) {
            if (forcibly) {
                handle.destroyForcibly();
            } else {
                handle.destroy();
            }
        }
    }
}
