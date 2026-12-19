package com.triumphinteractive.reload.verification.proof;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Preserves a source file byte-for-byte for destructive reload proofs. */
public final class SourceSnapshot implements AutoCloseable {
    private final Path path;
    private final byte[] original;

    public SourceSnapshot(final Path path) throws IOException {
        this.path = path.toAbsolutePath().normalize();
        this.original = Files.readAllBytes(this.path);
    }

    public String text() {
        return new String(original, java.nio.charset.StandardCharsets.UTF_8);
    }

    public byte[] bytes() {
        return original.clone();
    }

    @Override
    public void close() throws IOException {
        ReloadProofServer.atomicReplace(path, original);
        if (!Arrays.equals(original, Files.readAllBytes(path))) {
            throw new IOException("Source was not restored byte-for-byte: " + path);
        }
    }
}
