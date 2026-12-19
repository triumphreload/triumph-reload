package com.triumphinteractive.reload.verification.proof;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

public final class ProofRunLock implements BeforeAllCallback, AutoCloseable {
    private FileChannel channel;
    private FileLock lock;

    public ProofRunLock() {
    }

    static ProofRunLock acquire(final Path root) throws IOException {
        final Path path = root.resolve(".gradle/reload-proof.lock");
        Files.createDirectories(path.getParent());
        final ProofRunLock owner = new ProofRunLock();
        owner.channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            owner.lock = owner.channel.tryLock();
            if (owner.lock == null) {
                throw new IOException("Another reload proof/comparison run holds " + path + "; concurrent runs are refused");
            }
            return owner;
        } catch (IOException | OverlappingFileLockException exception) {
            owner.channel.close();
            throw new IOException("Another reload proof/comparison run holds " + path + "; concurrent runs are refused", exception);
        }
    }

    @Override
    public void beforeAll(final ExtensionContext context) {
        context.getRoot().getStore(ExtensionContext.Namespace.create(ProofRunLock.class))
            .computeIfAbsent("run", ignored -> {
                try {
                    return acquire(Path.of(System.getProperty("triumph.repoRoot")));
                } catch (IOException exception) {
                    throw new IllegalStateException(exception.getMessage(), exception);
                }
            });
    }

    @Override
    public void close() throws IOException {
        if (channel != null) {
            try {
                if (lock != null) {
                    lock.release();
                }
            } finally {
                channel.close();
            }
        }
    }
}
