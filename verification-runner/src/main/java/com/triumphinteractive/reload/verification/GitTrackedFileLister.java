package com.triumphinteractive.reload.verification;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

final class GitTrackedFileLister implements TrackedFileLister {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private final CommandExecutor commands;

    GitTrackedFileLister(CommandExecutor commands) {
        this.commands = commands;
    }

    @Override
    public List<Path> list(Path repositoryRoot) throws IOException {
        ProcessResult result = commands.execute(new CommandSpec(
            Path.of("git"), List.of("ls-files", "-z"),
            repositoryRoot, TIMEOUT));
        if (result.timedOut() || result.outputTruncated()) {
            throw new IOException("git tracked-file listing timed out");
        }
        if (result.exitCode() != 0) {
            throw new IOException("git tracked-file listing failed");
        }
        ArrayList<Path> paths = new ArrayList<>();
        for (String entry : result.standardOutput().split("\\u0000")) {
            if (!entry.isBlank()) {
                Path relative = Path.of(entry).normalize();
                if (relative.isAbsolute() || relative.startsWith("..")) {
                    throw new IOException("git returned an invalid tracked path");
                }
                paths.add(relative);
            }
        }
        return List.copyOf(paths);
    }
}
