package com.triumphinteractive.reload.proxy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs {@link TcpFailoverProxy} until {@code CLOSE} is written to the control file.
 * Each {@code FAILOVER host port} line selects the backend used by subsequently accepted connections.
 */
public final class TcpFailoverProxyMain {
    private TcpFailoverProxyMain() {
    }

    public static void main(final String[] args) throws IOException, InterruptedException {
        if (args.length != 4) {
            throw new IllegalArgumentException(
                "Usage: TcpFailoverProxyMain <publicPort> <backendHost> <backendPort> <controlFile>");
        }
        final int publicPort = Integer.parseInt(args[0]);
        final String backendHost = args[1];
        final int backendPort = Integer.parseInt(args[2]);
        final Path controlFile = prepareControlFile(Path.of(args[3]));
        final AtomicBoolean running = new AtomicBoolean(true);
        try (TcpFailoverProxy proxy = new TcpFailoverProxy(publicPort, backendHost, backendPort)) {
            System.out.println("PROXY_LISTENING publicPort=" + proxy.publicPort()
                + " backend=" + backendHost + ":" + backendPort);
            System.out.flush();
            long seenStamp = controlStamp(controlFile);
            while (running.get() && proxy.isListening()) {
                final long stamp = controlStamp(controlFile);
                if (stamp != seenStamp) {
                    seenStamp = stamp;
                    if (applyControl(Files.readAllLines(controlFile, StandardCharsets.UTF_8), proxy, running)) {
                        System.out.println("PROXY_BACKEND publicPort=" + proxy.publicPort()
                            + " listening=" + proxy.isListening());
                        System.out.flush();
                    }
                }
                Thread.sleep(50);
            }
        }
    }

    static Path prepareControlFile(final Path controlFile) throws IOException {
        final Path absolute = controlFile.toAbsolutePath();
        final Path parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        if (!Files.exists(absolute)) {
            Files.writeString(absolute, "", StandardCharsets.UTF_8);
        }
        return absolute;
    }

    static long controlStamp(final Path controlFile) throws IOException {
        return Files.size(controlFile) ^ Files.getLastModifiedTime(controlFile).toMillis();
    }

    static boolean applyControl(
        final List<String> lines,
        final TcpFailoverProxy proxy,
        final AtomicBoolean running
    ) {
        boolean changed = false;
        for (final String raw : lines) {
            final String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if ("CLOSE".equals(line)) {
                running.set(false);
                return changed;
            }
            if (line.startsWith("FAILOVER ")) {
                final String[] parts = line.split("\\s+");
                if (parts.length != 3) {
                    throw new IllegalArgumentException("Control line must be 'FAILOVER host port': " + line);
                }
                proxy.failOverTo(parts[1], Integer.parseInt(parts[2]));
                changed = true;
            } else {
                throw new IllegalArgumentException("Unknown control line: " + line);
            }
        }
        return changed;
    }
}
