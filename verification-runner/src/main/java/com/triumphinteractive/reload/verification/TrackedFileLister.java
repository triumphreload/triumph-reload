package com.triumphinteractive.reload.verification;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

@FunctionalInterface
interface TrackedFileLister {
    List<Path> list(Path repositoryRoot) throws IOException;
}
